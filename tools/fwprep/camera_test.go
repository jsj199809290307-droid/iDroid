// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestCameraInstallAndUpgrade(t *testing.T) {
	root := t.TempDir()
	profilePath := filepath.Join(root, cameraProfile)
	if err := os.MkdirAll(filepath.Dir(profilePath), 0755); err != nil {
		t.Fatal(err)
	}
	var devices []any
	for _, name := range []string{"Back Camera", "Front Camera"} {
		devices = append(devices, map[string]any{"uniqueName": name, "MultiStream": map[string]any{"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}, "Video": map[string]any{}}}})
	}
	if err := writePlist(profilePath, map[string]any{
		"AVCaptureDevices": devices,
		"AVCaptureDeviceCommonSettings": map[string]any{
			"initialMemoryPoolSizeDistributionsMB": map[string]any{"Default": 100, "RealTime": 200, "WriteCombine": 50},
			"BackgroundBlurSupported":              true,
			"SemanticRenderingVersion":             3,
			"SWFRVersion":                          2,
			"DCProcessorVersion":                   1,
			"softISPSupported":                     true,
		},
	}); err != nil {
		t.Fatal(err)
	}
	tree := filepath.Join(t.TempDir(), "DeviceTree")
	if err := os.WriteFile(tree, tinyTree(), 0644); err != nil {
		t.Fatal(err)
	}
	if err := installRegistry(root, tree); err != nil {
		t.Fatal(err)
	}
	// Older local IPSW installs retain only the generated registry.
	if err := os.Remove(filepath.Join(root, registryDir, registryTree)); err != nil {
		t.Fatal(err)
	}
	module := filepath.Join(t.TempDir(), "provider")
	caps := filepath.Join(t.TempDir(), "caps.json")
	run := func(payload, inventory string) {
		t.Helper()
		if err := os.WriteFile(module, []byte(payload), 0644); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(caps, []byte(inventory), 0644); err != nil {
			t.Fatal(err)
		}
		if err := cameraCmd([]string{root, module, caps}); err != nil {
			t.Fatal(err)
		}
	}
	read := func(path string) []byte {
		t.Helper()
		b, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	original := read(profilePath)
	rear := `{"Back Camera":{"width":4096,"height":3072}}`
	both := `{"Back Camera":{"width":4096,"height":3072},"Front Camera":{"width":3264,"height":2448}}`
	run("first", rear)
	registry := filepath.Join(root, registryDir, registryFile)
	first := read(registry)
	run("first", rear)
	if !bytes.Equal(first, read(registry)) {
		t.Fatal("second boot changed service IDs or duplicated services")
	}
	pref := filepath.Join(root, "private/var/mobile/Library/Preferences/com.apple.camera.plist")
	var defaults struct {
		CAMUserPreferenceCaptureEncodingBehavior                           int
		CAMUserPreferenceDidPerformSpatialOverCaptureHighEfficiencyUpgrade bool
	}
	if _, err := plist.Unmarshal(read(pref), &defaults); err != nil || defaults.CAMUserPreferenceCaptureEncodingBehavior != 1 || !defaults.CAMUserPreferenceDidPerformSpatialOverCaptureHighEfficiencyUpgrade {
		t.Fatalf("first-launch encoding preferences = %+v, error %v", defaults, err)
	}
	if err := writePlist(pref, map[string]any{"CAMUserPreferenceCaptureEncodingBehavior": 2, "other": true}); err != nil {
		t.Fatal(err)
	}
	chosen := read(pref)
	act := filepath.Join(filepath.Dir(pref), "com.apple.act.plist")
	var panorama map[string]any
	if _, err := plist.Unmarshal(read(act), &panorama); err != nil || panorama["robustPano.enable"] != false {
		t.Fatalf("panorama preferences = %v, error %v", panorama, err)
	}
	if err := writePlist(act, map[string]any{"robustPano.enable": true, "other": true}); err != nil {
		t.Fatal(err)
	}
	explicit := read(act)
	run("updated", both)
	if !bytes.Equal(explicit, read(act)) {
		t.Fatal("upgrade replaced panorama preferences")
	}
	if !bytes.Equal(chosen, read(pref)) {
		t.Fatal("upgrade replaced user preferences")
	}
	if !bytes.Equal(original, read(profilePath+".idroid-original")) {
		t.Fatal("upgrade replaced source profile")
	}
	if string(read(filepath.Join(root, "System/Library/MediaCapture/ISP.mediacapture"))) != "updated" {
		t.Fatal("provider was not upgraded")
	}
	var got map[string]any
	if _, err := plist.Unmarshal(read(profilePath), &got); err != nil {
		t.Fatal(err)
	}
	if len(got["AVCaptureDevices"].([]any)) != 2 {
		t.Fatal("upgrade lost the front camera")
	}
	common := got["AVCaptureDeviceCommonSettings"].(map[string]any)
	pools := common["initialMemoryPoolSizeDistributionsMB"].(map[string]any)
	if pools["RealTime"] != uint64(24) || common["BackgroundBlurSupported"] != false ||
		common["SemanticRenderingVersion"] != uint64(0) || common["SWFRVersion"] != uint64(0) ||
		common["DCProcessorVersion"] != uint64(0) {
		t.Fatalf("common camera settings not trimmed: %#v", common)
	}
	for _, class := range []string{"AppleCamera", "AppleM2ScalerCSCDriver"} {
		if !bytes.Contains(first, []byte(class)) {
			t.Fatalf("missing registry class %s", class)
		}
	}
}

func TestCameraUltraWide(t *testing.T) {
	presets := func() map[string]any {
		return map[string]any{"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}}}
	}
	profile := func(names ...string) []byte {
		var devices []any
		for _, name := range names {
			devices = append(devices, map[string]any{"uniqueName": name, "MultiStream": presets()})
		}
		b, err := plist.Marshal(map[string]any{"AVCaptureDevices": devices}, plist.BinaryFormat)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	lens := cameraLens{Width: 4080, Height: 3060}
	three := map[string]cameraLens{"Back Camera": lens, "Front Camera": lens, ultraWideCamera: lens}
	out, err := configureCameraProfile(profile("Back Camera", "Back Dual Wide Camera", "Back Ultra Wide Camera", "Front Camera"), three, true)
	if err != nil {
		t.Fatal(err)
	}
	var got struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &got); err != nil {
		t.Fatal(err)
	}
	streams := map[string]uint64{}
	for _, d := range got.AVCaptureDevices {
		streams[d["uniqueName"].(string)] = d["iDroidStream"].(uint64)
	}
	if len(streams) != 3 || streams["Back Camera"] != 5 || streams["Back Ultra Wide Camera"] != 6 || streams["Front Camera"] != 7 {
		t.Fatalf("streams = %v", streams)
	}
	// A profile without an ultra wide device keeps the other two.
	if out, err = configureCameraProfile(profile("Back Camera", "Front Camera"), three, true); err != nil {
		t.Fatal(err)
	}
	var two struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &two); err != nil || len(two.AVCaptureDevices) != 2 {
		t.Fatalf("without the device: %d devices, error %v", len(two.AVCaptureDevices), err)
	}
	for name, want := range map[string]string{"Back SuperWide Camera": ultraWideCamera, "Back Dual Wide Camera": "", "Back Triple Camera": "", "Front Camera": "Front Camera"} {
		if got := profileLensName(name); got != want {
			t.Errorf("profileLensName(%q) = %q, want %q", name, got, want)
		}
	}
}

// The cloned telephoto device opens the kernel's telephoto stream (mode 9; camera mode 8 is the
// hardware encoder's) and reports the back telephoto port.
func TestCameraTelephotoStream(t *testing.T) {
	presets := map[string]any{"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}}}
	source, err := plist.Marshal(map[string]any{"AVCaptureDevices": []any{
		map[string]any{"uniqueName": "Back Camera", "MultiStream": presets},
		map[string]any{"uniqueName": "Front Camera", "MultiStream": presets},
	}}, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	lens := cameraLens{Width: 4080, Height: 3060}
	out, err := configureCameraProfile(source, map[string]cameraLens{
		"Back Camera": lens, "Front Camera": lens, telephotoCamera: lens,
	}, true)
	if err != nil {
		t.Fatal(err)
	}
	var got struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &got); err != nil {
		t.Fatal(err)
	}
	var tele map[string]any
	for _, d := range got.AVCaptureDevices {
		if d["uniqueName"] == telephotoCamera {
			tele = d
		}
	}
	if tele == nil {
		t.Fatal("no telephoto device in the profile")
	}
	if tele["iDroidStream"] != uint64(9) || tele["iDroidPortType"] != "PortTypeBackTelephoto" ||
		tele["baseCaptureDeviceUniqueName"] != "Back Camera" {
		t.Fatalf("telephoto device = %v", tele)
	}
}

// D27 on an S24 Ultra: the ultra wide device has no session presets of its own. It takes the
// back camera's names.
func TestCameraUltraWideWithoutPresets(t *testing.T) {
	device := func(name string, presets bool) map[string]any {
		multi := map[string]any{}
		if presets {
			multi["AVCaptureSessionPresets"] = map[string]any{
				"Common": map[string]any{}, "Photo": map[string]any{}, "High": map[string]any{},
				"High60": map[string]any{}, "AVCaptureSessionPreset3840x2160": map[string]any{},
			}
		}
		return map[string]any{"uniqueName": name, "MultiStream": multi}
	}
	lens := cameraLens{Width: 4080, Height: 3060}
	three := map[string]cameraLens{"Back Camera": lens, "Front Camera": lens, ultraWideCamera: lens}
	build := func(devices ...any) []map[string]any {
		b, err := plist.Marshal(map[string]any{"AVCaptureDevices": devices}, plist.BinaryFormat)
		if err != nil {
			t.Fatal(err)
		}
		out, err := configureCameraProfile(b, three, true)
		if err != nil {
			t.Fatal(err)
		}
		var got struct{ AVCaptureDevices []map[string]any }
		if _, err := plist.Unmarshal(out, &got); err != nil {
			t.Fatal(err)
		}
		return got.AVCaptureDevices
	}
	got := build(device("Back Camera", true), device("Back Ultra Wide Camera", false), device("Front Camera", true))
	if len(got) != 3 {
		t.Fatalf("%d devices, want 3", len(got))
	}
	for _, d := range got {
		if d["uniqueName"] != "Back Ultra Wide Camera" {
			continue
		}
		presets := d["MultiStream"].(map[string]any)["AVCaptureSessionPresets"].(map[string]any)
		if _, ok := presets["Photo"]; !ok || len(presets) != 3 {
			t.Fatalf("ultra wide presets = %v", presets)
		}
	}

	// The back lens is processed first and rejects 60 fps. Its filtering must not remove
	// High60 from the following preset-less ultra wide, whose own 1080p60 works.
	no60, yes60 := false, true
	three = map[string]cameraLens{
		"Back Camera": {Width: 4096, Height: 3072, VideoWidth: 3840, VideoHeight: 2160,
			Video60x720: &no60, Video60x1080: &no60},
		ultraWideCamera: {Width: 4080, Height: 3060, VideoWidth: 1920, VideoHeight: 1080,
			Video60x720: &yes60, Video60x1080: &yes60},
		"Front Camera": lens,
	}
	got = build(device("Back Camera", true), device("Back Ultra Wide Camera", false), device("Front Camera", true))
	var backPresets, ultraPresets map[string]any
	for _, d := range got {
		presets := d["MultiStream"].(map[string]any)["AVCaptureSessionPresets"].(map[string]any)
		switch d["uniqueName"] {
		case "Back Camera":
			backPresets = presets
		case "Back Ultra Wide Camera":
			ultraPresets = presets
		}
	}
	if _, ok := backPresets["High60"]; ok {
		t.Fatalf("back camera kept its rejected High60: %v", backPresets["High60"])
	}
	high60, ok := ultraPresets["High60"].(map[string]any)
	if !ok || high60["DeviceFormat"] != "1080p60" {
		t.Fatalf("ultra wide lost its independent High60: %v", ultraPresets)
	}
}

// An iPad's firmware: its profile is J310's, its front camera the ultra wide one, and the
// provider still reads the D27 path.
func TestCameraPadProfile(t *testing.T) {
	root := t.TempDir()
	pad := filepath.Join(root, padCameraProfile)
	if err := os.MkdirAll(filepath.Dir(pad), 0755); err != nil {
		t.Fatal(err)
	}
	var devices []any
	for _, name := range []string{"Back Camera", "Front Ultra Wide Camera", "Front Virtual Camera"} {
		devices = append(devices, map[string]any{"uniqueName": name, "MultiStream": map[string]any{"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}}}})
	}
	if err := writePlist(pad, map[string]any{"AVCaptureDevices": devices}); err != nil {
		t.Fatal(err)
	}
	tree := filepath.Join(t.TempDir(), "DeviceTree")
	if err := os.WriteFile(tree, tinyTree(), 0644); err != nil {
		t.Fatal(err)
	}
	if err := installRegistry(root, tree); err != nil {
		t.Fatal(err)
	}
	module := filepath.Join(t.TempDir(), "provider")
	caps := filepath.Join(t.TempDir(), "caps.json")
	if err := os.WriteFile(module, []byte("provider"), 0644); err != nil {
		t.Fatal(err)
	}
	// A telephoto-equipped host must not break the iPad path: no D27 sensor files
	// exist here, and no telephoto device belongs in the J310 profile.
	if err := os.WriteFile(caps, []byte(`{"Back Camera":{"width":4096,"height":3072},"Front Camera":{"width":3840,"height":2160},"Back Telephoto Camera":{"width":4096,"height":3072,"DisplayZoom":3.2}}`), 0644); err != nil {
		t.Fatal(err)
	}
	for boot := 0; boot < 2; boot++ {
		if err := cameraCmd([]string{root, module, caps}); err != nil {
			t.Fatal(err)
		}
		want, err := os.ReadFile(pad)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := os.Stat(filepath.Join(root, "private/var/mobile/Library/Preferences/com.apple.act.plist")); !os.IsNotExist(err) {
			t.Fatal("phone panorama default applied to iPad")
		}
		got, err := os.ReadFile(filepath.Join(root, cameraProfile))
		if err != nil || !bytes.Equal(got, want) {
			t.Fatalf("boot %d: the provider's copy differs from the iPad's profile (%v)", boot, err)
		}
		var profile map[string]any
		if _, err := plist.Unmarshal(got, &profile); err != nil {
			t.Fatal(err)
		}
		var found []string
		for _, entry := range profile["AVCaptureDevices"].([]any) {
			d := entry.(map[string]any)
			found = append(found, fmt.Sprint(d["uniqueName"], "=", d["iDroidStream"]))
		}
		if got := strings.Join(found, ","); got != "Back Camera=5,Front Camera=7" {
			t.Fatalf("boot %d: devices %s", boot, got)
		}
	}
}

func TestCameraResolutionPresets(t *testing.T) {
	// The 4K preset exists only where the inventory found a real 4K30 stream (VideoWidth/Height);
	// a sensor that has no such stream keeps no 4K preset (#3462). Video sizes follow the
	// continuous stream's, so a lens whose inventory gives none is capped at 720p, and one
	// below 720p gets a Video format of its own.
	for _, lens := range []struct {
		cameraLens
		uhd  bool
		high string // what the generic High preset resolves to
	}{
		{cameraLens{Width: 4096, Height: 3072, VideoWidth: 3840, VideoHeight: 2160}, true, "1080p30"},
		{cameraLens{Width: 2304, Height: 1728, VideoWidth: 1920, VideoHeight: 1080}, false, "1080p30"},
		{cameraLens{Width: 640, Height: 480}, false, "Video"},
		{cameraLens{Width: 320, Height: 240}, false, "Video"},
	} {
		presets := map[string]any{"AVCaptureSessionPreset640x480": map[string]any{}, "High": map[string]any{}, "Photo": map[string]any{}}
		for _, size := range []string{"1280x720", "1920x1080", "3840x2160"} {
			presets["AVCaptureSessionPreset"+size] = map[string]any{}
		}
		source, err := plist.Marshal(map[string]any{"AVCaptureDevices": []any{map[string]any{
			"uniqueName": "Front Camera", "MultiStream": map[string]any{"AVCaptureSessionPresets": presets},
		}}}, plist.BinaryFormat)
		if err != nil {
			t.Fatal(err)
		}
		out, err := configureCameraProfile(source, map[string]cameraLens{"Front Camera": lens.cameraLens}, true)
		if err != nil {
			t.Fatal(err)
		}
		var result struct {
			AVCaptureDevices []struct {
				MultiStream struct {
					AVCaptureSessionPresets map[string]struct{ DeviceFormat string }
					AVCaptureDeviceFormats  map[string]struct {
						Width, Height       int
						CaptureStreamFormat string
					}
				}
			}
		}
		if _, err := plist.Unmarshal(out, &result); err != nil {
			t.Fatal(err)
		}
		m := result.AVCaptureDevices[0].MultiStream
		sensor := fmt.Sprintf("%dx%d", lens.Width, lens.Height)
		widths := []int{1280, 1920}
		if lens.uhd {
			widths = append(widths, 3840)
		} else if _, ok := m.AVCaptureSessionPresets["AVCaptureSessionPreset3840x2160"]; ok {
			t.Fatalf("%s has a 4K preset without a 4K30 stream", sensor)
		}
		for _, width := range widths {
			key := fmt.Sprintf("AVCaptureSessionPreset%dx%d", width, width*9/16)
			got := m.AVCaptureDeviceFormats[m.AVCaptureSessionPresets[key].DeviceFormat]
			want := m.AVCaptureDeviceFormats[m.AVCaptureSessionPresets["High"].DeviceFormat]
			if lens.Width >= width && lens.Height >= width*9/16 {
				want.Width, want.Height = width, width*9/16
			}
			if got != want || got.CaptureStreamFormat != sensor {
				t.Fatalf("%s %s = %+v, want %+v", sensor, key, got, want)
			}
		}
		vga := m.AVCaptureDeviceFormats[m.AVCaptureSessionPresets["AVCaptureSessionPreset640x480"].DeviceFormat]
		if vga.Width != min(lens.Width, 640) || vga.Height != min(lens.Height, 480) || vga.CaptureStreamFormat != sensor {
			t.Fatalf("%s VGA format = %+v", sensor, vga)
		}
		if m.AVCaptureSessionPresets["Photo"].DeviceFormat != "12MP" || m.AVCaptureSessionPresets["High"].DeviceFormat != lens.high {
			t.Fatalf("other presets changed: %+v", m.AVCaptureSessionPresets)
		}
	}
}

// Live Photo capture needs the active still format to be an iris format: AVFoundation's
// AVCapturePhotoOutput.livePhotoCaptureSupported is NO unless activeFormat.isIrisSupported is
// YES, which the profile's photo format carries. Iris video stabilization is not copied: the
// GPU stabilization pipeline is unavailable in iDroid and makes Live Photo movies lose their
// video track.
func TestCameraKeepsIrisSupport(t *testing.T) {
	camera := func(name string, iris bool) map[string]any {
		still := map[string]any{"Width": 4096, "Height": 3072, "CaptureStreamFormat": "Photo"}
		if iris {
			still["IrisSupported"] = true
			still["IrisVideoStabilizationSupported"] = true
		}
		return map[string]any{"uniqueName": name, "MultiStream": map[string]any{
			"AVCaptureSessionPresets": map[string]any{
				"AVCaptureSessionPresetPhoto":    map[string]any{"DeviceFormat": "12MP"},
				"AVCaptureSessionPreset1280x720": map[string]any{"DeviceFormat": "720p30"},
			},
			"AVCaptureDeviceFormats": map[string]any{
				"12MP":   still,
				"720p30": map[string]any{"Width": 1280, "Height": 720, "CaptureStreamFormat": "Video"},
			},
		}}
	}
	source, err := plist.Marshal(map[string]any{"AVCaptureDevices": []any{camera("Back Camera", true), camera("Front Camera", false)}}, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	lens := cameraLens{Width: 4096, Height: 3072}
	out, err := configureCameraProfile(source, map[string]cameraLens{"Back Camera": lens, "Front Camera": lens}, true)
	if err != nil {
		t.Fatal(err)
	}
	var got struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &got); err != nil {
		t.Fatal(err)
	}
	formats := map[string]map[string]any{}
	for _, d := range got.AVCaptureDevices {
		formats[d["uniqueName"].(string)] = d["MultiStream"].(map[string]any)["AVCaptureDeviceFormats"].(map[string]any)
	}
	backStill := formats["Back Camera"]["12MP"].(map[string]any)
	if backStill["IrisSupported"] != true || backStill["IrisVideoStabilizationSupported"] != false {
		t.Fatalf("back camera still format iris flags = %#v", backStill)
	}
	if _, ok := formats["Back Camera"]["720p30"].(map[string]any)["IrisSupported"]; ok {
		t.Fatalf("back camera video format gained iris support: %#v", formats["Back Camera"]["720p30"])
	}
	if _, ok := formats["Front Camera"]["12MP"].(map[string]any)["IrisSupported"]; ok {
		t.Fatalf("front camera still format gained iris support: %#v", formats["Front Camera"]["12MP"])
	}
}

// The profile's Microphone device is kept as the firmware has it: cameracaptured makes its
// audio capture source from it, and without it the camera has no audio input.
func TestCameraKeepsMicrophone(t *testing.T) {
	microphone := map[string]any{
		"uniqueName": "Microphone", "mediaType": "soun", "prefersDecoupledIO": true,
		"stereoAudioCaptureSupported":  true,
		"AVCaptureSessionPresetCommon": map[string]any{"BitRatePerChannelForPreferredSampleRate": 96000},
	}
	source, err := plist.Marshal(map[string]any{"AVCaptureDevices": []any{
		map[string]any{"uniqueName": "Back Camera", "MultiStream": map[string]any{"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}}}},
		microphone,
	}}, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	out, err := configureCameraProfile(source, map[string]cameraLens{"Back Camera": {Width: 4096, Height: 3072}}, true)
	if err != nil {
		t.Fatal(err)
	}
	var got struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &got); err != nil {
		t.Fatal(err)
	}
	if len(got.AVCaptureDevices) != 2 {
		t.Fatalf("%d devices, want the camera and the microphone", len(got.AVCaptureDevices))
	}
	mic := got.AVCaptureDevices[1]
	if mic["uniqueName"] != "Microphone" || mic["mediaType"] != "soun" || mic["stereoAudioCaptureSupported"] != true || mic["iDroidStream"] != nil {
		t.Fatalf("microphone device changed: %#v", mic)
	}
	presets, _ := mic["AVCaptureSessionPresetCommon"].(map[string]any)
	if v, ok := presets["BitRatePerChannelForPreferredSampleRate"].(uint64); !ok || v != 96000 {
		t.Fatalf("microphone presets changed: %#v", mic["AVCaptureSessionPresetCommon"])
	}
}

// Without the host microphone link there is no guest input device: the camera profile must
// not offer Microphone, or cameracaptured starts an audio capture source that fails with
// AVAudioSession !res and the capture session loops on start.
func TestCameraOmitsMicrophoneWhenHostHasNone(t *testing.T) {
	microphone := map[string]any{
		"uniqueName": "Microphone", "mediaType": "soun", "prefersDecoupledIO": true,
		"stereoAudioCaptureSupported":  true,
		"AVCaptureSessionPresetCommon": map[string]any{"BitRatePerChannelForPreferredSampleRate": 96000},
	}
	profile := map[string]any{"AVCaptureDevices": []any{
		map[string]any{"uniqueName": "Back Camera", "MultiStream": map[string]any{"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}}}},
		microphone,
	}}
	source, err := plist.Marshal(profile, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	lenses := map[string]cameraLens{"Back Camera": {Width: 4096, Height: 3072}}
	out, err := configureCameraProfile(source, lenses, false)
	if err != nil {
		t.Fatal(err)
	}
	var got struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(out, &got); err != nil {
		t.Fatal(err)
	}
	if len(got.AVCaptureDevices) != 1 || got.AVCaptureDevices[0]["uniqueName"] != "Back Camera" {
		t.Fatalf("devices = %#v, want only the back camera", got.AVCaptureDevices)
	}

	root := t.TempDir()
	profilePath := filepath.Join(root, cameraProfile)
	if err := os.MkdirAll(filepath.Dir(profilePath), 0755); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(profilePath, profile); err != nil {
		t.Fatal(err)
	}
	tree := filepath.Join(t.TempDir(), "DeviceTree")
	if err := os.WriteFile(tree, tinyTree(), 0644); err != nil {
		t.Fatal(err)
	}
	if err := installRegistry(root, tree); err != nil {
		t.Fatal(err)
	}
	module := filepath.Join(t.TempDir(), "provider")
	caps := filepath.Join(t.TempDir(), "caps.json")
	if err := os.WriteFile(module, []byte("provider"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(caps, []byte(`{"Back Camera":{"width":4096,"height":3072}}`), 0644); err != nil {
		t.Fatal(err)
	}
	if err := cameraCmd([]string{root, module, caps, "--no-microphone"}); err != nil {
		t.Fatal(err)
	}
	written, err := os.ReadFile(profilePath)
	if err != nil {
		t.Fatal(err)
	}
	var after struct{ AVCaptureDevices []map[string]any }
	if _, err := plist.Unmarshal(written, &after); err != nil {
		t.Fatal(err)
	}
	if len(after.AVCaptureDevices) != 1 || after.AVCaptureDevices[0]["uniqueName"] != "Back Camera" {
		t.Fatalf("cameraCmd --no-microphone devices = %#v", after.AVCaptureDevices)
	}
	if err := cameraCmd([]string{root, module, caps, "--bad-option"}); err == nil {
		t.Fatal("cameraCmd accepted an unknown option")
	}
}

// The profile advertises UHD30 and its 3840x2160 preset only when CameraLink's inventory found
// a real 3840x2160 Camera2 YUV stream at 30 fps. Generic presets stay at 1080p.
func TestCameraVideoUHD30(t *testing.T) {
	source, err := plist.Marshal(map[string]any{"AVCaptureDevices": []any{
		map[string]any{"uniqueName": "Back Camera", "MultiStream": map[string]any{
			"AVCaptureSessionPresets": map[string]any{
				"Common": map[string]any{}, "Photo": map[string]any{},
				"AVCaptureSessionPreset3840x2160": map[string]any{},
				"AVCaptureSessionPresetHigh":      map[string]any{},
			},
		}},
	}}, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	profile := func(lens cameraLens) (map[string]any, map[string]any) {
		t.Helper()
		out, err := configureCameraProfile(source, map[string]cameraLens{"Back Camera": lens}, true)
		if err != nil {
			t.Fatal(err)
		}
		var got struct{ AVCaptureDevices []map[string]any }
		if _, err := plist.Unmarshal(out, &got); err != nil {
			t.Fatal(err)
		}
		multi := got.AVCaptureDevices[0]["MultiStream"].(map[string]any)
		return multi["AVCaptureSessionPresets"].(map[string]any),
			multi["AVCaptureDeviceFormats"].(map[string]any)
	}
	presets, formats := profile(cameraLens{Width: 4096, Height: 3072, VideoWidth: 3840, VideoHeight: 2160})
	uhd, _ := formats["UHD30"].(map[string]any)
	if uhd == nil || fmt.Sprint(uhd["Width"]) != "3840" || fmt.Sprint(uhd["Height"]) != "2160" {
		t.Fatalf("4K-capable lens UHD30 format = %#v", formats["UHD30"])
	}
	if p, _ := presets["AVCaptureSessionPreset3840x2160"].(map[string]any); p == nil || p["DeviceFormat"] != "UHD30" {
		t.Fatalf("4K preset = %#v, want UHD30", presets["AVCaptureSessionPreset3840x2160"])
	}
	if high, _ := presets["AVCaptureSessionPresetHigh"].(map[string]any); high == nil || high["DeviceFormat"] != "1080p30" {
		t.Fatalf("High preset = %#v, want 1080p30", presets["AVCaptureSessionPresetHigh"])
	}
	format, _ := formats["1080p30"].(map[string]any)
	if format == nil || fmt.Sprint(format["Width"]) != "1920" || fmt.Sprint(format["Height"]) != "1080" {
		t.Fatalf("1080p30 format = %#v", formats["1080p30"])
	}

	// A lens with a 1080p but no real 4K30 Camera2 stream gets no UHD30 format or 4K preset.
	presets, formats = profile(cameraLens{Width: 4096, Height: 3072, VideoWidth: 1920, VideoHeight: 1080})
	if _, ok := formats["UHD30"]; ok {
		t.Fatalf("non-4K lens advertises UHD30: %v", formats)
	}
	if _, ok := presets["AVCaptureSessionPreset3840x2160"]; ok {
		t.Fatalf("non-4K lens has the 4K preset: %v", presets)
	}
	if high, _ := presets["AVCaptureSessionPresetHigh"].(map[string]any); high == nil || high["DeviceFormat"] != "1080p30" {
		t.Fatalf("non-4K High preset = %#v, want 1080p30", presets["AVCaptureSessionPresetHigh"])
	}
}

// Video formats follow the continuous stream's size: a legacy inventory (still size only)
// is capped at 720p, and only a 4K continuous stream advertises UHD30.
func TestCameraVideoFormatsFromContinuousSize(t *testing.T) {
	device := map[string]any{"uniqueName": "Back Camera", "MultiStream": map[string]any{
		"AVCaptureSessionPresets": map[string]any{"Common": map[string]any{}, "Photo": map[string]any{}, "High": map[string]any{}}}}
	formatsFor := func(lens cameraLens) map[string]any {
		b, err := plist.Marshal(map[string]any{"AVCaptureDevices": []any{device}}, plist.BinaryFormat)
		if err != nil {
			t.Fatal(err)
		}
		out, err := configureCameraProfile(b, map[string]cameraLens{"Back Camera": lens}, true)
		if err != nil {
			t.Fatal(err)
		}
		var got struct{ AVCaptureDevices []map[string]any }
		if _, err := plist.Unmarshal(out, &got); err != nil {
			t.Fatal(err)
		}
		return got.AVCaptureDevices[0]["MultiStream"].(map[string]any)["AVCaptureDeviceFormats"].(map[string]any)
	}
	legacy := formatsFor(cameraLens{Width: 4096, Height: 3072})
	if _, ok := legacy["UHD30"]; ok {
		t.Error("a legacy 12 MP inventory advertises UHD30")
	}
	if _, ok := legacy["1080p30"]; ok {
		t.Error("a legacy inventory without continuous dimensions advertises 1080p30")
	}
	if _, ok := legacy["720p30"]; !ok {
		t.Error("the legacy inventory lost the conservative 720p30")
	}
	uhd := formatsFor(cameraLens{Width: 4096, Height: 3072, VideoWidth: 3840, VideoHeight: 2160})
	if _, ok := uhd["UHD30"]; !ok {
		t.Error("a 4K continuous stream does not advertise UHD30")
	}
	small := formatsFor(cameraLens{Width: 4096, Height: 3072, VideoWidth: 640, VideoHeight: 480})
	if _, ok := small["720p30"]; ok {
		t.Error("a 640x480 continuous stream advertises 720p30")
	}
	if v, ok := small["Video"]; !ok {
		t.Error("a small continuous stream has no video format of its own")
	} else if dims := v.(map[string]any); fmt.Sprint(dims["Width"]) != "640" || fmt.Sprint(dims["Height"]) != "480" {
		t.Errorf("the small stream's format is %vx%v, want 640x480", dims["Width"], dims["Height"])
	}

	// The 60 fps presets take the 60 fps formats of the same size; the 30 fps ones keep theirs.
	var decoded cameraLens
	if err := json.Unmarshal([]byte(`{"video60Width":1920,"video60Height":1080}`), &decoded); err != nil {
		t.Fatal(err)
	}
	if decoded.Video60Width != 1920 || decoded.Video60Height != 1080 {
		t.Fatalf("the inventory's 60 fps dimensions did not decode: %+v", decoded)
	}
	sixtyPresets := func(lens cameraLens) map[string]any {
		b, err := plist.Marshal(map[string]any{"AVCaptureDevices": []any{map[string]any{
			"uniqueName": "Back Camera",
			"MultiStream": map[string]any{"AVCaptureSessionPresets": map[string]any{
				"Common": map[string]any{}, "Photo": map[string]any{},
				"High": map[string]any{}, "High60": map[string]any{}}}}},
		}, plist.BinaryFormat)
		if err != nil {
			t.Fatal(err)
		}
		out, err := configureCameraProfile(b, map[string]cameraLens{"Back Camera": lens}, true)
		if err != nil {
			t.Fatal(err)
		}
		var got struct{ AVCaptureDevices []map[string]any }
		if _, err := plist.Unmarshal(out, &got); err != nil {
			t.Fatal(err)
		}
		return got.AVCaptureDevices[0]["MultiStream"].(map[string]any)["AVCaptureSessionPresets"].(map[string]any)
	}
	sixty := sixtyPresets(cameraLens{Width: 1920, Height: 1080, VideoWidth: 1920, VideoHeight: 1080,
		Video60Width: 1920, Video60Height: 1080})
	if p, _ := sixty["High60"].(map[string]any); p == nil || p["DeviceFormat"] != "1080p60" {
		t.Errorf("High60 preset = %#v, want 1080p60", sixty["High60"])
	}
	if p, _ := sixty["High"].(map[string]any); p == nil || p["DeviceFormat"] != "1080p30" {
		t.Errorf("High preset = %#v, want 1080p30", sixty["High"])
	}
	thirtyOnly := sixtyPresets(cameraLens{Width: 1920, Height: 1080, VideoWidth: 1920, VideoHeight: 1080})
	if _, ok := thirtyOnly["High60"]; ok {
		t.Errorf("a 30 fps-only inventory kept High60: %#v", thirtyOnly["High60"])
	}
	thirtyFormats := formatsFor(cameraLens{Width: 1920, Height: 1080, VideoWidth: 1920, VideoHeight: 1080})
	if _, ok := thirtyFormats["1080p60"]; ok {
		t.Error("a 30 fps-only inventory advertises 1080p60")
	}
	sixty720 := formatsFor(cameraLens{Width: 1920, Height: 1080, VideoWidth: 1920, VideoHeight: 1080,
		Video60Width: 1280, Video60Height: 720})
	if _, ok := sixty720["720p60"]; !ok {
		t.Error("a proven 720p60 stream has no 720p60 format")
	}
	if _, ok := sixty720["1080p60"]; ok {
		t.Error("720p60-only capability advertises 1080p60")
	}

	// A rejected 720p60 mode must stay out even while 1080p60 remains eligible.
	boolPtr := func(v bool) *bool { return &v }
	independent := formatsFor(cameraLens{Width: 4096, Height: 3072, VideoWidth: 3840, VideoHeight: 2160,
		Video60Width: 1920, Video60Height: 1080, Video60x720: boolPtr(false), Video60x1080: boolPtr(true)})
	if _, ok := independent["720p60"]; ok {
		t.Error("independent eligibility recreates rejected 720p60 from the 1080p60 maximum")
	}
	if _, ok := independent["1080p60"]; !ok {
		t.Error("independent eligibility loses the working 1080p60")
	}
	var decodedIndependent cameraLens
	if err := json.Unmarshal([]byte(`{"video60_720":false,"video60_1080":true}`), &decodedIndependent); err != nil {
		t.Fatal(err)
	}
	if decodedIndependent.Video60x720 == nil || *decodedIndependent.Video60x720 ||
		decodedIndependent.Video60x1080 == nil || !*decodedIndependent.Video60x1080 {
		t.Fatalf("independent 60 fps flags did not decode: %+v", decodedIndependent)
	}
}

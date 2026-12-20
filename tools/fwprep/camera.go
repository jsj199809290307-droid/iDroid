// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/blacktop/go-plist"
)

type cameraLens struct {
	Width, Height                       int
	VideoWidth, VideoHeight             int   // the continuous stream's size, where the inventory says it
	Video60Width                        int   `json:"video60Width"` // legacy: the largest standard size Camera2 can stream at 60 fps
	Video60Height                       int   `json:"video60Height"`
	Video60x720                         *bool `json:"video60_720"` // independent eligibility where the inventory provides it
	Video60x1080                        *bool `json:"video60_1080"`
	PixelSize, FocalLength, LensFNumber *float64
	HasAutoFocus                        *bool
}

// The phone's capture profile (board D27). The guest provider reads this path on every device.
const cameraProfile = "System/Library/PrivateFrameworks/CMCapture.framework/D27/AVCaptureSession.plist"

// The iPad's (iPad14,1, board J310), which CMCapture itself reads there.
const padCameraProfile = "System/Library/PrivateFrameworks/CMCapture.framework/J310/AVCaptureSession.plist"

// The lens names the app's inventory uses, and what the guest provider makes of each: the stream
// byte its open of the kernel's device sends the app (iDroidStream) and the Fig port type its
// stream answers (iDroidPortType). "Back Ultra Wide Camera" is the back camera at its widest zoom
// ratio (the app's CameraLink.widestZoom); its D27 device is the profile's ultra wide one.
const ultraWideCamera = "Back Ultra Wide Camera"

// An iPad's only front camera (Center Stage), which becomes the "Front Camera".
const padFrontCamera = "Front Ultra Wide Camera"

// The telephoto the phone's own camera has but the D27 firmware does not (an iPhone 14 is
// dual-camera): its D27 device is cloned from the back camera's profile entry.
const telephotoCamera = "Back Telephoto Camera"

var cameraLensKinds = map[string]struct {
	stream int
	port   string
}{
	"Back Camera":   {5, "PortTypeBack"},
	ultraWideCamera: {6, "PortTypeBackSuperWide"},
	"Front Camera":  {7, "PortTypeFront"},
	telephotoCamera: {9, "PortTypeBackTelephoto"},
}

// The sensor IDs the guest's capture stack matches a stream to its sensor configuration by:
// the firmware's own wide (0x703), ultra wide (0x772) and front (0x714), and a new one for the
// telephoto the firmware has no configuration for (0x777).
var cameraSensorIDs = map[string]int{
	"Back Camera":   0x703,
	ultraWideCamera: 0x772,
	"Front Camera":  0x714,
	telephotoCamera: 0x777,
}

// profileLensName is the inventory's name of the D27 profile device `unique`, or "" for none: the
// wide lenses by their own names, and the ultra wide one by any name that says so.
func profileLensName(unique string) string {
	switch unique {
	case "Back Camera", "Front Camera", ultraWideCamera, telephotoCamera:
		return unique
	}
	folded := strings.ToLower(strings.ReplaceAll(unique, " ", ""))
	if strings.HasPrefix(folded, "back") && (strings.Contains(folded, "ultrawide") || strings.Contains(folded, "superwide")) &&
		!strings.Contains(folded, "dual") && !strings.Contains(folded, "triple") {
		return ultraWideCamera
	}
	return ""
}

func cameraCmd(args []string) error {
	if len(args) < 3 || len(args) > 4 || (len(args) == 4 && args[3] != "--no-microphone") {
		return fmt.Errorf("camera needs ROOT PROVIDER CAPABILITIES.json [--no-microphone]")
	}
	keepMicrophone := len(args) == 3
	var lenses map[string]cameraLens
	inventory, err := os.ReadFile(args[2])
	if err != nil {
		return err
	}
	if err := json.Unmarshal(inventory, &lenses); err != nil {
		return err
	}
	for name, lens := range lenses {
		if _, known := cameraLensKinds[name]; !known || lens.Width <= 0 || lens.Height <= 0 ||
			lens.Width > 4096 || lens.Height > 4096 || lens.Width*lens.Height > 4096*3072 || (lens.Width|lens.Height)&1 != 0 {
			return fmt.Errorf("unsupported camera %q geometry %dx%d", name, lens.Width, lens.Height)
		}
	}
	root := args[0]
	// An iPad root has its own board's profile (and, after this, our D27 copy of it).
	path := filepath.Join(root, padCameraProfile)
	if _, err := os.Stat(path); os.IsNotExist(err) {
		path = filepath.Join(root, cameraProfile)
	}
	original := path + ".idroid-original"
	source, err := os.ReadFile(original)
	if os.IsNotExist(err) {
		source, err = os.ReadFile(path)
		if err == nil {
			err = writeFileAtomic(original, source)
		}
	}
	if err != nil {
		return err
	}
	// Telephoto synthesis and the D27 sensor configuration are the phone profile's alone:
	// an iPad root has only its J310 files and cannot serve them.
	phoneProfile := path == filepath.Join(root, cameraProfile)
	if !phoneProfile {
		delete(lenses, telephotoCamera)
	}
	profile, err := configureCameraProfile(source, lenses, keepMicrophone)
	if err != nil {
		return err
	}
	module, err := os.ReadFile(args[1])
	if err != nil {
		return err
	}
	if len(module) == 0 {
		return fmt.Errorf("empty camera provider")
	}
	target := filepath.Join(root, "System/Library/MediaCapture/ISP.mediacapture")
	if err = os.MkdirAll(filepath.Dir(target), 0755); err != nil {
		return err
	}
	if err = writeCameraFile(target, module); err != nil {
		return err
	}
	if err = writeCameraFile(path, profile); err != nil {
		return err
	}
	if provided := filepath.Join(root, cameraProfile); provided != path {
		if err = os.MkdirAll(filepath.Dir(provided), 0755); err != nil {
			return err
		}
		if err = writeCameraFile(provided, profile); err != nil {
			return err
		}
	}
	if phoneProfile {
		if _, ok := lenses[telephotoCamera]; ok {
			if err := prepareTelephotoSensor(root); err != nil {
				return err
			}
		}
	}
	if err = defaultCameraEncoding(root); err != nil {
		return err
	}
	// The D27 guest selects robust panorama without a working robust processor.
	// Its high-resolution result then lacks CropRect and Camera crashes on stop.
	// Use the standard assembler for the bridged stream.
	if path == filepath.Join(root, cameraProfile) && lenses["Back Camera"].Width > 0 {
		if err = seedCameraPreference(root, "com.apple.act.plist", "robustPano.enable", false); err != nil {
			return err
		}
	}
	return publishCameraServices(filepath.Join(root, registryDir, registryFile))
}

func configureCameraProfile(source []byte, lenses map[string]cameraLens, keepMicrophone bool) ([]byte, error) {
	var profile map[string]any
	if _, err := plist.Unmarshal(source, &profile); err != nil {
		return nil, err
	}
	devices, _ := profile["AVCaptureDevices"].([]any)
	// The D27 profile is a dual-camera one: it has no telephoto device of its own. Where the
	// phone has that lens, give it a device cloned from the back camera's entry (the session
	// presets and stream formats are replaced with the telephoto lens's own below).
	if _, ok := lenses[telephotoCamera]; ok {
		hasTele := false
		var backEntry map[string]any
		for _, entry := range devices {
			device, _ := entry.(map[string]any)
			unique, _ := device["uniqueName"].(string)
			if profileLensName(unique) == telephotoCamera {
				hasTele = true
			}
			if unique == "Back Camera" {
				backEntry = device
			}
		}
		if !hasTele && backEntry != nil {
			raw, err := plist.Marshal(backEntry, plist.BinaryFormat)
			if err != nil {
				return nil, err
			}
			var clone map[string]any
			if _, err := plist.Unmarshal(raw, &clone); err != nil {
				return nil, err
			}
			clone["uniqueName"] = telephotoCamera
			// The ultra wide lens is attached to the back camera by this key (the capture
			// stack builds its multi-camera virtual device from it); attach the telephoto
			// the same way.
			clone["baseCaptureDeviceUniqueName"] = "Back Camera"
			devices = append(devices, clone)
		}
	}
	var active []any
	seen := map[string]bool{}
	matched := 0
	// The original back camera's preset names, which the ultra wide device takes where it
	// has none. Snapshot them before any lens filters its own mutable preset map.
	backPresets := []string{}
	hasFront := false
	for _, entry := range devices {
		device, _ := entry.(map[string]any)
		switch unique, _ := device["uniqueName"].(string); unique {
		case "Back Camera":
			multi, _ := device["MultiStream"].(map[string]any)
			presets, _ := multi["AVCaptureSessionPresets"].(map[string]any)
			for p := range presets {
				backPresets = append(backPresets, p)
			}
		case "Front Camera":
			hasFront = true
		}
	}
	for _, entry := range devices {
		device, _ := entry.(map[string]any)
		unique, _ := device["uniqueName"].(string)
		if mediaType, _ := device["mediaType"].(string); mediaType == "soun" {
			// The profile's audio capture device (Microphone), kept as the firmware has it
			// when the host has the microphone link up: cameracaptured makes its audio source
			// from this entry. Without the guest input device, an audio capture source makes
			// AVCaptureSession fail with AVAudioSession !res, so omit it when unavailable.
			if keepMicrophone {
				active = append(active, device)
			}
			continue
		}
		name := profileLensName(unique)
		if unique == padFrontCamera && !hasFront {
			// Presented as the phone's front camera: under its own name, with the phone's port
			// type, iPadOS never opened it. Its distortion correction is the Apple ISP's.
			name = "Front Camera"
			device["uniqueName"] = name
			delete(device, "geometricDistortionCorrection")
			delete(device, "GeometricDistortionCorrectionExpandsImageDimensions")
		}
		lens, ok := lenses[name]
		if !ok || seen[name] {
			continue
		}
		seen[name] = true
		multi, _ := device["MultiStream"].(map[string]any)
		presets, _ := multi["AVCaptureSessionPresets"].(map[string]any)
		origFormats, _ := multi["AVCaptureDeviceFormats"].(map[string]any)
		// AVFoundation reports Live Photo capture supported only while the active format is
		// an iris (still photo) format; the firmware marks its photo format so. Keep that flag
		// on the still format this profile makes (the phone's front and back cameras have it,
		// the ultra wide does not). Iris video stabilization stays off: it needs CMCapture's
		// GPU stabilization pipeline, whose Metal shaders fail to build on iDroid, and with
		// the stabilization flag set the Live Photo movie path keeps the larger stabilization
		// input (1716x1288) without delivering frames to the encoder (no video track).
		var iris map[string]any
		if photo, _ := presets["AVCaptureSessionPresetPhoto"].(map[string]any); photo != nil {
			if deviceFormat, _ := photo["DeviceFormat"].(string); deviceFormat != "" {
				iris, _ = origFormats[deviceFormat].(map[string]any)
			}
		}
		if iris == nil {
			iris, _ = origFormats["12MP"].(map[string]any)
		}
		if len(presets) == 0 && name == ultraWideCamera {
			// D27's ultra wide device has no presets of its own (an S24 Ultra's firmware): it
			// takes the back camera's names, each set to this lens's own format below.
			presets = map[string]any{}
			for _, p := range backPresets {
				presets[p] = map[string]any{}
			}
		}
		if len(presets) == 0 {
			if name == ultraWideCamera { // optional: only this lens is left out
				fmt.Fprintf(os.Stderr, "camera: %s has no D27 session presets; left out\n", name)
				delete(seen, name)
				continue
			}
			return nil, fmt.Errorf("%s has no D27 session presets", name)
		}
		format := fmt.Sprintf("%dx%d", lens.Width, lens.Height)
		newFormat := func(width, height, frameRate int) map[string]any {
			return map[string]any{"Width": width, "Height": height, "CaptureStreamFormat": format, "MaxFrameRateOverride": frameRate}
		}
		// Video formats come from the continuous (repeating preview) stream's dimensions,
		// not the still burst's: advertising UHD from a 12 MP still size would record
		// upscaled preview frames. An older inventory recorded only the still size and
		// says nothing of the continuous stream: conservatively offer 720p alone until
		// the inventory is regenerated with continuous dimensions.
		vw, vh := lens.VideoWidth, lens.VideoHeight
		if vw == 0 || vh == 0 {
			vw, vh = min(lens.Width, 1280), min(lens.Height, 720)
		}
		// Keep the firmware's standard format names so CameraUI lists the video
		// resolutions: 720p30, 1080p30, 720p60, 1080p60 and UHD30. UHD30 is offered
		// only where CameraLink found a real 3840x2160 Camera2 YUV stream at 30 fps;
		// the generic presets stay at 1080p (the firmware's High aliases 1920x1080).
		// A 60 fps format likewise needs Camera2's AE ranges and that YUV size's frame
		// duration. An inventory without its video60 dimensions offers no 60 fps.
		still := newFormat(lens.Width, lens.Height, 30)
		if iris != nil {
			if value, ok := iris["IrisSupported"]; ok {
				still["IrisSupported"] = value
				still["IrisVideoStabilizationSupported"] = false
			}
		}
		formats := map[string]any{"Common": map[string]any{}, "12MP": still}
		highestVideo := "12MP"
		highestSixty := ""
		allow720 := lens.Video60Width >= 1280 && lens.Video60Height >= 720
		allow1080 := lens.Video60Width >= 1920 && lens.Video60Height >= 1080
		if lens.Video60x720 != nil || lens.Video60x1080 != nil {
			// New inventories carry each size's own eligibility. The older maximum form
			// remains supported, but cannot recreate a mode rejected on its own.
			allow720 = lens.Video60x720 != nil && *lens.Video60x720
			allow1080 = lens.Video60x1080 != nil && *lens.Video60x1080
		}
		if vw >= 1280 && vh >= 720 {
			highestVideo = "720p30"
			formats["720p30"] = newFormat(1280, 720, 30)
			if allow720 {
				highestSixty = "720p60"
				formats["720p60"] = newFormat(1280, 720, 60)
			}
		}
		if vw >= 1920 && vh >= 1080 {
			highestVideo = "1080p30"
			formats["1080p30"] = newFormat(1920, 1080, 30)
			if allow1080 {
				highestSixty = "1080p60"
				formats["1080p60"] = newFormat(1920, 1080, 60)
			}
		}
		hasUHD := vw >= 3840 && vh >= 2160
		if hasUHD {
			formats["UHD30"] = newFormat(3840, 2160, 30)
		}
		if highestVideo == "12MP" {
			// The continuous stream is below 720p: video presets take its own
			// dimensions, never the still burst's full resolution.
			highestVideo = "Video"
			formats["Video"] = newFormat(vw, vh, 30)
		}
		videoPresetFormat := func(p string) string {
			if strings.HasSuffix(p, "High60") && highestSixty != "" {
				return highestSixty
			}
			for _, name := range []string{"UHD30", "1080p30", "720p30"} {
				if _, ok := formats[name]; !ok {
					continue
				}
				switch {
				case name == "UHD30" && strings.Contains(p, "3840x2160"),
					name == "1080p30" && strings.Contains(p, "1920x1080"),
					name == "720p30" && strings.Contains(p, "1280x720"):
					return name
				}
			}
			return highestVideo
		}
		for p := range presets {
			if p == "Common" {
				continue
			}
			if strings.HasSuffix(p, "High60") && highestSixty == "" {
				// Do not show a 60 fps choice that would silently record at 30 fps.
				delete(presets, p)
				continue
			}
			if strings.Contains(p, "3840x2160") && !hasUHD {
				delete(presets, p)
				continue
			}
			f := highestVideo
			if strings.Contains(p, "Photo") {
				f = "12MP"
			} else if strings.HasSuffix(p, "640x480") && lens.Width >= 640 && lens.Height >= 480 {
				// A VGA data output needs a 4:3 device format even when the
				// same physical stream also supplies 720p video (#2658).
				f = "640x480"
				formats[f] = map[string]any{"Width": 640, "Height": 480, "CaptureStreamFormat": format, "MaxFrameRateOverride": 30}
			} else {
				f = videoPresetFormat(p)
			}
			preset := map[string]any{"DeviceFormat": f, "MinFrameRate": 15, "MaxFrameRate": 30}
			if strings.HasSuffix(f, "60") {
				preset["MinFrameRate"] = 60
				preset["MaxFrameRate"] = 60
			}
			presets[p] = preset
		}
		maxFrameRate := 30
		if highestSixty != "" {
			maxFrameRate = 60
		}
		device["stillImageNoiseReductionAndFusionScheme"] = 0
		device["MultiStream"] = map[string]any{"AVCaptureSessionPresets": presets, "AVCaptureDeviceFormats": formats,
			"FigCaptureStreamFormats": map[string]any{format: map[string]any{"SensorWidth": lens.Width, "SensorHeight": lens.Height, "MaxFrameRate": maxFrameRate, "SensorID": cameraSensorIDs[name]}}}
		// D27's ultra wide tuning has no focus actuator or gravity factor: the capture
		// stack reads those for a stream that has autofocus, so this lens keeps the
		// profile's fixed-focus behavior even if Camera2 reports autofocus.
		if lens.HasAutoFocus != nil && name != ultraWideCamera {
			device["hasAutoFocus"] = *lens.HasAutoFocus
			if !*lens.HasAutoFocus {
				device["smoothAutoFocusSupported"] = false
			}
		}
		if name == ultraWideCamera {
			// The Apple ISP's geometric distortion correction needs stream outputs
			// (IntermediateTap) that the Camera2 passthrough does not provide; with
			// it enabled the video graph fails to build for the ultra wide stream.
			delete(device, "geometricDistortionCorrection")
			delete(device, "GeometricDistortionCorrectionExpandsImageDimensions")
		}
		props := map[string]any{}
		for key, value := range map[string]*float64{"PixelSize": lens.PixelSize, "FocalLength": lens.FocalLength, "LensFNumber": lens.LensFNumber} {
			if value != nil {
				props[key] = *value
			}
		}
		device["iDroidLensProperties"] = props
		kind := cameraLensKinds[name]
		device["iDroidStream"] = kind.stream
		device["iDroidPortType"] = kind.port
		active = append(active, device)
		matched++
	}
	// The ultra wide lens is optional: a profile without its device keeps the other two.
	want := len(lenses)
	if _, wide := lenses[ultraWideCamera]; wide && !seen[ultraWideCamera] {
		fmt.Fprintf(os.Stderr, "camera: the D27 profile has no ultra wide device; %s left out\n", ultraWideCamera)
		want--
	}
	if matched == 0 || matched != want {
		return nil, fmt.Errorf("no matching D27 profile for the available lenses")
	}
	profile["AVCaptureDevices"] = active
	// Trim the firmware's large initial camera memory pools and turn off Apple-ISP/Neural
	// effects (Portrait blur/lighting, SemanticRendering, SoftISP, SmartCamera) that the
	// Camera2 NV12 passthrough never uses, so cameracaptured fits alongside iOS on 8 GB
	// phones without pinning hundreds of megabytes or prewarming unused compute shaders.
	if common, ok := profile["AVCaptureDeviceCommonSettings"].(map[string]any); ok {
		if _, ok := common["initialMemoryPoolSizeDistributionsMB"].(map[string]any); ok {
			common["initialMemoryPoolSizeDistributionsMB"] = map[string]any{
				"Default": 8, "RealTime": 24, "WriteCombine": 4,
			}
		}
		for _, k := range []string{
			"BackgroundBlurSupported", "BackgroundReplacementSupported",
			"ReactionEffectsSupported", "StudioLightingSupported",
			"smartCameraSupported", "softISPSupported",
			"livePhotoVitalityScoringSupported", "objectDetectionSupported",
			"faceTrackingSupported",
		} {
			if _, ok := common[k]; ok {
				common[k] = false
			}
		}
		for _, k := range []string{"SemanticRenderingVersion", "SWFRVersion", "DCProcessorVersion"} {
			if _, ok := common[k]; ok {
				common[k] = 0
			}
		}
	}
	return plist.Marshal(profile, plist.BinaryFormat)
}

// prepareTelephotoSensor gives the guest's capture stack a sensor configuration for the
// telephoto, which the dual-camera firmware does not have: its ModuleConfig cloned from the
// wide lens's with a new sensor ID, and a CameraSetup tuning entry and default sensor ID for
// PortTypeBackTelephoto. The tuning values are the wide lens's own; they are unused where the
// Apple ISP is off (the Camera2 NV12 passthrough), but the lookup must succeed.
func prepareTelephotoSensor(root string) error {
	dir := filepath.Join(root, "System/Library/PrivateFrameworks/CMCapture.framework/D27")
	raw, err := os.ReadFile(filepath.Join(dir, "BackWide-ModuleConfig.plist"))
	if err != nil {
		return err
	}
	var module map[string]any
	if _, err := plist.Unmarshal(raw, &module); err != nil {
		return err
	}
	sensor, _ := module["ModuleConfig"].(map[string]any)["Sensor"].(map[string]any)
	if sensor == nil {
		return fmt.Errorf("BackWide-ModuleConfig.plist has no Sensor")
	}
	sensor["SensorID"] = cameraSensorIDs[telephotoCamera]
	sensor["SensorID_String"] = fmt.Sprintf("0x%04x", cameraSensorIDs[telephotoCamera])
	out, err := plist.Marshal(module, plist.BinaryFormat)
	if err != nil {
		return err
	}
	if err := writeCameraFile(filepath.Join(dir, "BackTelephoto-ModuleConfig.plist"), out); err != nil {
		return err
	}

	setupPath := filepath.Join(dir, "CameraSetup.plist")
	raw, err = os.ReadFile(setupPath)
	if err != nil {
		return err
	}
	var setup map[string]any
	if _, err := plist.Unmarshal(raw, &setup); err != nil {
		return err
	}
	tuning, _ := setup["TuningParameters"].(map[string]any)
	if tuning == nil {
		return fmt.Errorf("CameraSetup.plist has no TuningParameters")
	}
	back, _ := tuning["PortTypeBack"].(map[string]any)
	if back == nil {
		return fmt.Errorf("CameraSetup.plist has no PortTypeBack tuning")
	}
	tuning["PortTypeBackTelephoto"] = map[string]any{
		fmt.Sprintf("0x%04x", cameraSensorIDs[telephotoCamera]): back[fmt.Sprintf("0x%04x", cameraSensorIDs["Back Camera"])]}
	ids, _ := tuning["DefaultSensorIDs"].(map[string]any)
	if ids != nil {
		ids["PortTypeBackTelephoto"] = fmt.Sprintf("0x%04x", cameraSensorIDs[telephotoCamera])
	}
	out, err = plist.Marshal(setup, plist.BinaryFormat)
	if err != nil {
		return err
	}
	return writeCameraFile(setupPath, out)
}

func writeCameraFile(path string, data []byte) error {
	old, err := os.ReadFile(path)
	if err == nil && bytes.Equal(old, data) {
		return nil
	}
	if err != nil && !os.IsNotExist(err) {
		return err
	}
	return writeFileAtomic(path, data)
}

// The D27 software capture path can encode JPEG. Only seed the default when
// the guest user has not already selected a capture format.
func defaultCameraEncoding(root string) error {
	return seedCameraPreference(root, "com.apple.camera.plist", "CAMUserPreferenceCaptureEncodingBehavior", 1)
}

func seedCameraPreference(root, file, key string, value any) error {
	path := filepath.Join(root, "private/var/mobile/Library/Preferences", file)
	prefs := map[string]any{}
	raw, err := os.ReadFile(path)
	if err == nil {
		if _, err = plist.Unmarshal(raw, &prefs); err != nil {
			return err
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	if _, ok := prefs[key]; ok {
		return nil
	}
	prefs[key] = value
	if key == "CAMUserPreferenceCaptureEncodingBehavior" {
		// CameraUI otherwise migrates Most Compatible back to High Efficiency
		// on first launch, requesting a file type the software encoder lacks.
		prefs["CAMUserPreferenceDidPerformSpatialOverCaptureHighEfficiencyUpgrade"] = true
	}
	out, err := plist.Marshal(prefs, plist.BinaryFormat)
	if err != nil {
		return err
	}
	if err = os.MkdirAll(filepath.Dir(path), 0755); err != nil {
		return err
	}
	return writeFileAtomic(path, out)
}

func publishCameraServices(path string) error {
	tree, err := readRegistry(path)
	if err != nil {
		return err
	}
	_, children, _ := registryNodes(tree)
	for _, child := range children {
		platform, services, _ := registryNodes(child)
		class, _ := platform.get("class")
		if class != vStr("AppleARMPE") {
			continue
		}
		ids := &ids{maxRegistryID(tree) + 1}
		for _, s := range cameraServices(ids) {
			idx := -1
			for i, entry := range services {
				node, _, _ := registryNodes(entry)
				cls, _ := node.get("class")
				if cls == vStr(s.class) {
					id, _ := node.get("id")
					v, ok := id.(vNum)
					if !ok {
						return fmt.Errorf("invalid %s service ID", s.class)
					}
					s.id = uint64(v)
					idx = i
					break
				}
			}
			if idx < 0 {
				services = append(services, nodeValue(s))
			} else {
				services[idx] = nodeValue(s)
			}
		}
		platform.set("children", services)
		return writeCameraFile(path, serializeRegistry(tree))
	}
	return fmt.Errorf("camera registry has no AppleARMPE")
}

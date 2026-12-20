// SPDX-License-Identifier: GPL-3.0-or-later

// The emulated AppleJPEGDriver user client: CMPhoto's CMPhotoUnifiedJPEGEncoder encodes
// intermediate JPEG frames through it when it is present.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace idroid::applejpeg {

// Whether this process should see the AppleJPEGDriver service.
bool available();

// A user-client method (io_connect_method on AppleJPEGDriver). Returns an IOReturn; fills
// out (sized to the caller's output count) on success.
int32_t method(uint32_t selector, const std::string& in, std::vector<uint8_t>& out);

}  // namespace idroid::applejpeg

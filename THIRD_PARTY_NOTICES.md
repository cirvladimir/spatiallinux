# Third-party software

## Bundled in the APK

The native libraries in `jniLibs/arm64-v8a/` are unmodified binaries from Termux's aarch64
packages, renamed to `lib*.so` so Android lets the app run them. They run as separate
programs; SpatialLinux's own code does not link against them.

| File | Package (version) | License | Source |
|---|---|---|---|
| `libproot.so`, `libproot-loader.so` | Termux `proot` 5.1.107.97 | GPL-2.0-or-later | https://github.com/termux/proot/tree/v5.1.107.97 (build recipe: https://github.com/termux/termux-packages/tree/master/packages/proot) |
| `libtalloc.so` | Termux `libtalloc` 2.5.0 | LGPL-3.0-or-later | https://www.samba.org/ftp/talloc/talloc-2.5.0.tar.gz |
| `libandroid-shmem.so` | Termux `libandroid-shmem` 0.7 | BSD-3-Clause | https://github.com/termux/libandroid-shmem/tree/v0.7 |

### libandroid-shmem license

```
Copyright (c) 2013, Sergii Pylypenko
Copyright (c) 2017, Fredrik Fornwall
All rights reserved.

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice, this
  list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright notice, this
  list of conditions and the following disclaimer in the documentation and/or
  other materials provided with the distribution.

* Neither the name of the copyright holder nor the names of its
  contributors may be used to endorse or promote products derived from
  this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

The full texts of the GPL-2.0 and LGPL-3.0 are included in the source archives linked above.

## Downloaded on the headset, not bundled

- **Debian.** On first launch the app downloads the official `debian:trixie-slim` image for
  arm64 from Docker Hub (pinned by its SHA-256 digest in `LinuxEnv.java`), and later installs
  packages from Debian's own repositories with apt. That software comes straight from Debian
  under its own licenses; see https://www.debian.org/legal/ and the files under
  `/usr/share/doc/` inside the installed system.
- **Optional extras** picked on the first-launch screen come from their publishers: VS Code
  from Microsoft (code.visualstudio.com, under Microsoft's license), Node.js from NodeSource's
  apt repository, Chromium, Git and Python from Debian.

## Artwork

- **Tux** (launcher icon): Larry Ewing (lewing@isc.tamu.edu) and The GIMP.

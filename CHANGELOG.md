# Changelog

What changed in each version of the app, newest first. The layout follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

Nothing yet.

## [1.1] - 2026-12-29

### Added

- *Who can connect*: limit the server to this device (127.0.0.1) or to a reverse proxy, which can add HTTPS. Behind a
  proxy, only the client that guesses passwords is blocked, and the login cookie is sent over HTTPS only.

## [1.0] - 2026-12-28

First version, published as a pre-release: tested on an emulated Android 15 device, not yet on a physical phone.

### Added

- HTTP file server for Android 8 and newer, with a port you can choose (1024 to 65535)
- Several users, each with a name, a password and their own folder
- Web page to browse, upload, download, zip, rename, move, copy and delete files, edit text and preview media
- WebDAV at `/dav/`, to use the folder as a network drive
- Running in the background, and starting with the device after the first unlock
- Protection against password guessing: repeated failed logins are blocked for a growing time

### Known limits

- HTTP is not encrypted, so use the app only on networks you trust
- Android 11 and newer block `Android/data` and `Android/obb`; on Android 8 to 10, SD cards are read-only
- WebDAV does not support custom properties or shared locks
- Mounting as a network drive on Windows and macOS has not been tested

[Unreleased]: https://github.com/MrCruello/android-http-file-server-with-login/compare/v1.1...main
[1.1]: https://github.com/MrCruello/android-http-file-server-with-login/compare/v1.0...v1.1
[1.0]: https://github.com/MrCruello/android-http-file-server-with-login/releases/tag/v1.0

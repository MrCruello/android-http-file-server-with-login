# Contributing

Bug reports, fixes and ideas are welcome.

## Report a problem

Open an [issue](https://github.com/MrCruello/android-http-file-server-with-login/issues) with:

- the app version, Android version, and phone brand and model
- what you did, what you expected, and what happened instead
- for browser or network drive problems, the browser or program and its system

Leave out passwords, and names of files or folders you want to keep private.

**Security problems**, such as a way to see files outside a user's folder or to get in without a password: please do
not post the details publicly. Open an issue that only says you found a security problem, and ask how to send the rest.

Reports from physical phones are especially useful: does the server start after a restart, and does it still answer
after an hour with the screen off? So are reports about network drives on Windows and macOS.

## Set up

You need JDK 21 and the Android SDK, or Android Studio. No signing key is needed: without one, the build uses your own
debug key. An APK built that way does not install over a released version, so uninstall that first (this removes its
users and settings).

```bash
./gradlew test :app:lintRelease     # what is checked on every pull request
./gradlew :app:assembleRelease      # app/build/outputs/apk/release/app-release.apk
```

To work on the web page or WebDAV you need no phone. This runs the server on your computer, with the login
alice / secret:

```bash
./gradlew :server:devServer -Pport=8080 -Phome=/some/test/folder
```

Use a folder with files you can afford to lose. Restart the command to see changes.

The README explains [how the code is put together](README.md#how-it-is-put-together).

## Make a change

For anything larger than a fix, open an issue first, so we can agree on the idea before you spend time on it.

1. Fork the repository and make a branch.
2. Make one change per pull request, and add a test for it where possible. Server tests are in
   `server/src/test/kotlin/fileserver/ServerTest.kt`, app tests in `app/src/test/kotlin/fileserver/app/AppTest.kt`.
3. If people using the app will notice the change, add a line under *Unreleased* in [CHANGELOG.md](CHANGELOG.md).
4. Open a pull request against `main` and say what you tested, and on which device. The checks must pass.

### Rules that keep files safe

- Every path from a request goes through `UserRoot.resolve` or `resolveItem`. Never build a `File` from a request
  directly.
- Uploads and copies are written to a temporary file first and then moved into place (`FileOps.viaTemp`), so a failure
  never damages an existing file.
- The web page inserts file names with `textContent`, never as HTML, and loads nothing from other sites.
- Large files are streamed, never read into memory as a whole.

### Other rules

- `server/` stays free of Android code. It may only use Java features that exist on Android 8 (API 26).
- Follow the style of the code around your change, and explain *why* in comments, not *what*.
- Never commit a signing key, password or built APK.

By contributing, you agree that your work is released under the [MIT license](LICENSE).

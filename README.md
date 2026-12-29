# File Server for Android

[![Build APK](https://github.com/MrCruello/android-http-file-server-with-login/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/MrCruello/android-http-file-server-with-login/actions/workflows/build.yml)

Manage the files on an Android phone, tablet or TV box from any device on the same network, in a browser or as a
network drive (WebDAV). Each user logs in with a name and password and sees only their own folder. The server runs in
the background and can start when the device starts. Android 8 or newer.

> **HTTP is not encrypted.** Others on the same network could read passwords and files. Use it on networks you trust,
> and do not open the port to the internet. For HTTPS, put a [reverse proxy](#limit-who-can-connect) in front.

## Screenshots

![The web page on a computer, showing folders and files with sizes and dates](docs/screenshots/web-desktop.png)

<p>
  <img src="docs/screenshots/app.png" width="49%" alt="The Android app: server running with its address, two users, the port and start at boot options, and who can connect">
  <img src="docs/screenshots/web-phone.png" width="49%" alt="The web page on a phone in dark mode, with two folders selected">
</p>

*Left: the Android app. Right: the web page on a phone, in dark mode.*

## Set up

1. On the device, download the APK from the
   [releases page](https://github.com/MrCruello/android-http-file-server-with-login/releases) and open it. Android asks
   to allow installing from this source. The [changelog](CHANGELOG.md) lists what is new in each version.
2. Open **File Server** and tap **Allow** for each item under *Needs your permission*.
3. Tap **Add user**, enter a name and password, and choose the folder that user may see.
4. Tap **Start**. Open the address shown, for example `http://192.168.1.20:8080`, on another device.

*Options* has the port (1024 to 65535) and the *Start when the device starts* switch. *Who can connect* limits which devices reach the server.

### If the server stops, or does not start with the device

- After a restart, unlock the device once. Android keeps files encrypted until then.
- Do not use *Force stop* on the app: Android then blocks it from starting until you open it again.
- Some brands stop background apps on their own. Look for these settings (names vary by version):
  - Xiaomi, Redmi, Poco: app info, turn on *Autostart*, and set *Battery saver* to *No restrictions*
  - Samsung: *Battery*, *Background usage limits*, add the app to *Never sleeping apps*
  - Huawei, Honor: *App launch*, set the app to *Manage manually* and allow everything
  - Oppo, Realme, OnePlus, Vivo: allow *Auto launch* and *Background activity*

  <https://dontkillmyapp.com> has steps for each brand.

## Limit who can connect

The limit covers everything: the login, the web page and WebDAV.

- **Any device on the network:** the default.
- **Only this device:** the server listens on 127.0.0.1, so other devices cannot connect.
- **Only a reverse proxy:** others must go through the proxy, which can add HTTPS. If the proxy runs on the same device,
  keep the proxy address 127.0.0.1 and forward to `http://127.0.0.1:8080`. If it runs on another machine, enter that
  machine's IPv4 address, and give both machines a fixed address in your router.

The proxy must:

- give the app its own (sub)domain, such as `files.example.com`; a path such as `example.com/files` does not work
- add the client's address to `X-Forwarded-For`, so that someone guessing passwords is blocked alone and not together
  with everyone else (with several proxies in a row, the last one must pass on the real client's address as last entry)
- set `X-Forwarded-Proto`, so that browsers send the login only over HTTPS

Caddy does this by default:

```
files.example.com {
    reverse_proxy 192.168.1.20:8080
}
```

nginx:

```nginx
server {
    listen 443 ssl;
    server_name files.example.com;
    ssl_certificate     /path/to/fullchain.pem;
    ssl_certificate_key /path/to/privkey.pem;

    location / {
        proxy_pass http://192.168.1.20:8080;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        client_max_body_size 0;         # allow large uploads
        proxy_request_buffering off;    # and pass them on directly
        proxy_buffering off;
        proxy_read_timeout 1h;
        proxy_send_timeout 1h;
    }
}
```

Between a proxy on another machine and the phone, the traffic is still plain HTTP.

## Use as a network drive (WebDAV)

The address is the one shown in the app plus `/dav/`.

- **macOS:** Finder, *Go*, *Connect to Server*, `http://192.168.1.20:8080/dav/`
- **Linux:** in the file manager, `dav://192.168.1.20:8080/dav/`
- **Android and iOS:** any file manager with WebDAV support
- **rclone:** `rclone config create phone webdav url=http://192.168.1.20:8080/dav vendor=owncloud user=NAME pass=PASSWORD --obscure`
- **Windows:** by default Windows refuses passwords over HTTP. Run this once in a Command Prompt as administrator:

  ```bat
  reg add HKLM\SYSTEM\CurrentControlSet\Services\WebClient\Parameters /v BasicAuthLevel /t REG_DWORD /d 2 /f
  net stop WebClient
  net start WebClient
  ```

  Then *This PC*, *Map network drive*, `http://192.168.1.20:8080/dav/`. Windows limits files on such drives to 50 MB
  unless you raise `FileSizeLimitInBytes` in the same registry key. The web page has no such limit.

## Limits

- Android 11 and newer block `Android/data` and `Android/obb` for all apps.
- On Android 8 to 10, SD cards can be read but not changed.
- Android refuses file names that contain `: ? * " < > |`.
- WebDAV: custom properties and shared locks are not supported. Locks are forgotten when the server restarts.

## Build

Needs JDK 21 and the Android SDK (`ANDROID_HOME`), or Android Studio. To help with the project, see
[CONTRIBUTING.md](CONTRIBUTING.md).

```bash
./gradlew :app:assembleRelease     # app/build/outputs/apk/release/app-release.apk
./gradlew test                     # server tests on a real port, app tests on simulated Android 8, 10 and 16
./gradlew :server:devServer -Pport=8080 -Phome=/some/folder    # the server on a computer: alice / secret
```

**Signing key:** Android installs an update only if it is signed with the same key as the installed app. The key is
private, so it is not in this repository. To build updates, put your own `signing/` folder (`release.jks` and
`signing.properties`) in the project folder; git ignores it. Without it, the build uses your computer's debug key.

### On GitHub

Every push and pull request to `main` is tested and built by [a workflow](.github/workflows/build.yml). Download the
APK from the run's page under *Actions*. It is signed with a throwaway key, so it does not install over a released
version. To sign it with your own key, add two repository secrets under *Settings*, *Secrets and variables*, *Actions*:

- `SIGNING_KEY_BASE64`: the output of `base64 -w0 signing/release.jks` (on macOS, `base64 -i signing/release.jks`)
- `SIGNING_PASSWORD`: the part after `password=` in `signing/signing.properties`

## How it is put together

- `server/`: the whole HTTP server as plain Kotlin, without Android code
  - `UserRoot.kt`: the only way from a request path to a file; keeps users inside their folder
  - `Auth.kt`: passwords (salted PBKDF2), sessions, and slowing down password guessing
  - `FileServer.kt`, `FileApi.kt`, `WebDav.kt`: routing, the web page's API, WebDAV
  - `src/main/resources/web/`: the web page
- `app/`: the Android app: foreground service, boot receiver, settings and screen

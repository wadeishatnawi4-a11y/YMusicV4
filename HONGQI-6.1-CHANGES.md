# Hongqi Play 6.1 (versionCode 6010) — sign in with a code

Why: the head unit's WebView is Chrome 61 (Android 8.1). Google's sign-in page no longer runs on it,
so "Next" does nothing on the car (it works in the emulator, whose WebView is new).

What changed (5 files):
- androidApp/.../TvCodeSignIn.kt (new): "sign in with a code" like YouTube on a TV (OAuth device flow of
  the YouTube TV client). The car shows a code + QR; open google.com/device on the phone, type the code,
  approve. The token is stored and renewed automatically.
- androidApp/.../YMusicApplication.kt: the QR tab of the login screen now opens the code sign-in
  (this build has no QR relay service, so the old QR could not sign the car in).
- androidApp/.../MainActivity.kt: starts the token refresher.
- engine-js/src/logic/yt/cookies.ts: without web cookies, sends the code sign-in token as
  "Authorization: Bearer".
- engine-js/src/logic/yt/login.ts: the code sign-in token counts as signed in.
- commonUi/.../YtLoginScreen.kt: the toggle reads "تسجيل بالكود".
- gradle.properties: 6.1 / 6010.

EXPERIMENTAL: Google has been restricting this TV flow for non-Google apps. If the code page on the
phone refuses, or videos still play signed-out after approving, the flow is blocked for this client.

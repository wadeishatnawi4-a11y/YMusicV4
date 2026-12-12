// Hongqi: hands the YouTube / Google cookies of the sign-in browser (GeckoView) to the app, which
// copies them into the WebView cookie store the engine reads. Sent whenever a cookie of those sites
// changes (at most twice a second) and once at start.
"use strict";
let timer = null;
async function send() {
  timer = null;
  try {
    const out = [];
    for (const d of ["youtube.com", "google.com"]) {
      const cs = await browser.cookies.getAll({ domain: d });
      for (const c of cs) {
        out.push({ name: c.name, value: c.value, domain: c.domain, path: c.path, secure: c.secure,
          httpOnly: c.httpOnly, hostOnly: c.hostOnly, exp: c.expirationDate || 0 });
      }
    }
    await browser.runtime.sendNativeMessage("hqapp", { type: "cookies", cookies: out });
  } catch (e) {
    // the app is not listening yet: the next cookie change sends again
  }
}
function later() { if (!timer) timer = setTimeout(send, 500); }
browser.cookies.onChanged.addListener((ch) => {
  const d = (ch.cookie && ch.cookie.domain) || "";
  if (d.endsWith("youtube.com") || d.endsWith("google.com")) later();
});
later();

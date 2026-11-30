# Telewhisp

**Private messaging, straight from your phone to your friend's.** No phone number, no email, no server in between.

[العربية](#العربية) · [Get it on Google Play](https://play.google.com/store/apps/details?id=com.hamsa.chat)

## What it is

Telewhisp is a messenger for Android and Windows. You pick a name and start: there is no account on any server, because there is no server. Messages, pictures, files and calls go directly between the two devices, encrypted end to end.

It also has a library of free books (and books you write yourself), games to play alone or with friends, and a small companion that lives at the bottom of the screen. It speaks 11 languages.

## How it keeps your messages private

- **Identity:** each device makes its own key pair. Your friend's key is checked every time you connect, and you can compare a safety number to be sure no one is in the middle.
- **Direct links:** devices connect to each other with WebRTC. Public STUN servers are used only to find the way between the two devices; they never see the messages.
- **When a friend is away:** a message is sealed with a secret only the two friends share, signed, and left on public relays (MQTT brokers and ntfy) until the friend comes back. The relays only ever see locked bytes. Pictures and files that can't go directly are encrypted with their own one-time key (AES-256-GCM) before they are left on a relay, for about three hours.
- **Without internet:** text messages can hop between nearby Telewhisp phones over Bluetooth and nearby Wi-Fi (no pairing), still sealed end to end.
- **On the device:** everything stored is encrypted with AES-256-GCM. With a passcode set, the key is derived from it with PBKDF2-SHA256 (600,000 rounds) and exists only in memory while the app is unlocked.
- **No analytics, no ads, no tracking.** Nothing is sent to us, because there is no "us" in the middle.

## What is in this repository

| Folder | What it is |
|---|---|
| `app/src/main/assets/index.html` | The whole app interface and logic (one page, shared by Android and Windows) |
| `app/src/main/java/com/hamsa/chat/` | The Android shell: notifications, calls, chat bubbles, background service, Bluetooth hopping, sharing |
| `desktop/` | The Windows app (Electron), which runs the same page |

The app id is still `com.hamsa.chat`: the app was called Hamsa before it became Telewhisp.

## Building

**Android:** Android SDK and Gradle 8.13, JDK 17.

```
gradle assembleGithubDebug
```

Release builds are signed with the project's own key, which is not part of this repository. Two editions share the code: `github` (the APK you can share yourself) and `play` (the Google Play edition).

**Windows:** Node.js 22.

```
cd desktop
mkdir app && cp ../app/src/main/assets/index.html app/index.html
npm install
npx electron-builder --win
```

## Reporting a security problem

Please write to **kerfalkhaled7@gmail.com** before making it public, so it can be fixed first.

## Child safety

Telewhisp has zero tolerance for child sexual abuse and exploitation. Read our [Child Safety Standards](CHILD_SAFETY.md) and how to report abuse.

## License

Telewhisp is free software under the [GNU General Public License v3.0](LICENSE). You may study, change and share it; anything built from it must stay open under the same license. The name "Telewhisp" and its logo are not covered by the license and may not be used for other apps.

---

## العربية

**تطبيق مراسلة خاص، من هاتفك إلى هاتف صديقك مباشرة.** بلا رقم هاتف ولا بريد، وبلا خادم بينكما.

### كيف يحمي رسائلك

- **الهوية:** كل جهاز يصنع مفاتيحه بنفسه، ويُتحقق من مفتاح صديقك في كل اتصال، ويمكنكما مقارنة «رقم الأمان» للتأكد أنه لا أحد بينكما.
- **اتصال مباشر:** تتصل الأجهزة ببعضها عبر WebRTC. خوادم STUN العامة تساعد فقط على إيجاد الطريق بين الجهازين ولا ترى الرسائل.
- **حين يكون صديقك غير متصل:** تُقفل الرسالة بسرّ لا يعرفه إلا أنتما وتُوقَّع، ثم تُترك على خوادم وسيطة عامة حتى يعود. الخوادم لا ترى إلا بيانات مقفلة. والصور والملفات تُشفَّر بمفتاح خاص بها قبل تركها، لنحو ثلاث ساعات.
- **دون إنترنت:** الرسائل النصية تقفز بين هواتف Telewhisp القريبة عبر البلوتوث، وتبقى مشفّرة من الطرف إلى الطرف.
- **على الجهاز:** كل ما يُحفظ مشفّر بـ AES-256-GCM، ومع رمز القفل يُشتق المفتاح منه بـ PBKDF2-SHA256.
- **لا إحصائيات ولا إعلانات ولا تتبع.**

### الرخصة

Telewhisp برنامج حر بموجب رخصة GNU GPL الإصدار 3: يمكنك دراسته وتعديله ومشاركته، وكل ما يُبنى منه يبقى مفتوحًا بنفس الرخصة. اسم «Telewhisp» وشعاره ليسا مشمولين بالرخصة.

# Sign-in for a Catalogue the reader runs

A Catalogue that answers 401 can be signed in to: the reader gives a username and password, typed or read
from a code the server shows (OPDShelf's panel, "Connect your apps"), and the Tool sends them as HTTP Basic
auth. This is not an account (ADR 0003 holds): the Tool runs no service, and the Sign-in goes only to the
Catalogue's own server, which the reader chose. Self-hosters (Calibre's content server, calibre-web, Kavita,
OPDShelf) and Standard Ebooks' patron feed (ADR 0001) all use it.

- **Only HTTP Basic, only over HTTPS.** The transport has no cleartext path, so a password never crosses the
  network in the clear.
- **Sent only to its origin.** A Sign-in belongs to an origin (scheme, host, port) and goes with every request
  there, each redirect hop judged on its own, so a redirect to another host carries none. Downloads from that
  origin send it too.
- **Kept only once it works.** A Sign-in is tried with the request it is for and stored only when the
  Catalogue accepts it, so a mistyped password is never kept. Signing in again replaces it.
- **Stored on this phone only, sealed.** `catalogue-sign-ins` in the Tool's files holds every Sign-in, encrypted
  with AES-256-GCM under a key in the phone's Android Keystore, which never leaves it. It is never part of
  `reading-data.json`, so never in a backup or an export of it, and never logged. A file that can't be opened
  (data restored to another phone, whose Keystore lacks the key) counts as no Sign-ins: lost, never exposed.
- **Forgotten with its Catalogue.** Removing the last listed Catalogue on an origin removes its Sign-in.
- **Typed in plain sight.** The SDK's text editor can't hide what is typed, so the password shows while it is
  typed, and never again. A masked field is a follow-up.

**Reading a code needs ML Kit.** A Light Tool can reach the camera only through the SDK's
`LightQrCodeScanner`: CameraX is not on the Tool's compile classpath nor on Light's dependency allowlist, and
the platform camera needs a Context, which Light's lint forbids a Tool to hold. That scanner is ML Kit's, so
"Scan a code" brings back what DESIGN's "Dependencies" left out: ML Kit, CameraX, Google Play services,
Firebase components and Google's Data Transport, and the release APK goes from 5.2 MB to about 28 MB. Data
Transport is ML Kit's channel for usage metrics, which sits badly with ADR 0003's "no telemetry". This is the
open trade-off of this decision, to settle before it goes upstream: a scanner without ML Kit needs Light to
expose a camera frame source or a ZXing-based scanner to Tools.

## Considered Options

- A username and password in the address (`https://ana:secret@books.example.org/`): the address is the
  Catalogue's key, so the password would be stored in `reading-data.json` and shown on the list.
- A server's own API key (OPDShelf's read-only keys): one server's scheme, where Basic auth is every OPDS
  server's.
- Typing only, no code: no ML Kit, but entering a server address, username and password on the LP3 keyboard
  is the slowest part of adding a home server, and OPDShelf already shows the code.

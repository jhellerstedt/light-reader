# Progress sync with the reader's own server

A Book downloaded from a Catalogue on the reader's own OPDShelf, signed in to (ADR 0010), shares its reading
position with that server both ways, over OPDShelf's own API: `GET` and `PUT /api/progress/{document}` for the
position, `PUT /api/marks` for read. So a Book read on KOReader, a Kobo or OPDShelf's web reader picks up on
the phone where it was left, and the other way round. This amends ADR 0003: the Tool still has no account and
no service of its own, but it now uses the network for a third thing, and only with a server the reader runs
and signed in to. Its "Considered Options" already named this way out: an existing self-hostable protocol,
not a service.

- **Only OPDShelf, only signed in.** A Catalogue's origin is known to be OPDShelf when one of its feeds
  declares OPDShelf's namespace (`https://github.com/danielpereod/opdshelf/ns`), and a Book syncs only when
  it came from such an origin and the origin has a Sign-in, which every request sends. Nothing else ever
  syncs; a Book sideloaded or from Gutenberg makes no request.
- **What is sent.** The Book's position as OPDShelf's readers write it: the KOReader-style path of its Spine
  item (`/body/DocFragment[N]/body`, N counting every itemref in the package), its share of the Book, up to 40
  characters of its text on each side, this install's random device id, the device name "Light Phone III",
  and the time it was read. A Book finished or unfinished on the phone sends its read mark when that changed.
  The document is named by KOReader's partial MD5 of the file. Nothing else: no Shelf, no Catalogue, no
  reading time.
- **Found by its text.** A position from another reader is found again by the text around it, whitespace
  aside, nearest the share it was read at, in the Spine item it names first; else the share of the Book. A
  Place is never moved by an exact path: other readers' paths name elements Reader doesn't keep.
- **The newer one is offered, never forced.** Opening a Book that syncs asks OPDShelf in the background once
  the whole Book is in, never delaying a Page, at most every 30 s. A position read later than the Place, and
  not on the Page showing, is offered at the foot of the Page ("Further on Kobo Libra, 47%", "Go there"); a
  turn or the controls drop it. Times are compared in the phone's clock, OPDShelf's `server_time` giving the
  gap. A read mark newer than the Place marks the Book Finished.
- **Sent on leaving.** The Place and Finished go to OPDShelf when the reading view hides or the Tool pauses,
  outliving the screen. One that can't be sent waits in `catalogue-sync.json` and goes before the next
  request; the server keeps the newest by read time.
- **Kept apart.** `catalogue-sync.json` holds the device id, the origins known to be OPDShelf, each Book's
  document id and last sent mark, and the pushes waiting: no Sign-in, and never part of `reading-data.json`,
  so never in an export.

An OPDShelf Catalogue added before this is known to be one only once one of its feeds is fetched again.

## Considered Options

- KOReader's sync protocol (`/syncs/progress`, kosync): every KOReader server speaks it, but it carries no
  context text, so a position from a reader with other paths can't be found, and it has its own accounts,
  separate from the Catalogue's Sign-in. OPDShelf answers both; its own API is the one that carries text.
- Push only: simpler, but the phone would never pick up a Book read elsewhere, which is the point.
- Moving the Place silently to the newer position: surprising when the other device was a glance, and it
  would lose the phone's Place without a way back.

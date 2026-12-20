# Images on the Page

A Book's pictures show on its Pages, in the flow of its text, and a tap on one opens it on a screen of its
own. Until now a picture was its alt text, a Caption, and Gutenberg's no-images Edition was preferred. Now
the with-images Edition is preferred (`PREFER_IMAGES_EDITION`), so an illustrated Book reads as printed.

- **What is a picture.** An `<img>` standing alone, or opening a block before any of its text, whose source is
  a JPEG, PNG, GIF or WebP in the package's manifest, at most 32 MB and 50 million pixels, with a size its
  header gives. It is an Image block of its own, the ids waiting for text anchored at it, so a Chapter whose
  heading opens on a headpiece starts at the headpiece; one opening a heading keeps with it. The cover
  (`cover-image`, or EPUB 2's `<meta name="cover">`) is never one: a Book opens on its text. An `<img>` in
  running text, a drop cap (an alt of a letter or two) or anything else that isn't a picture is its alt text,
  so `<img alt="T"/>HE` reads "THE". SVG stays skipped.
- **Laid out as a line.** An Image block is one unbreakable line of the text's layout: a Compose placeholder
  as tall as the picture, its paragraph's line height set to match. The Paginator needs nothing new: a line
  never splits, and a line taller than a Page has a Page to itself (ADR 0007). Its size is fixed when the
  Spine item is read, from the header alone: the column's width, never more than the picture's own pixels
  times the screen density, and never taller than a Page. So pagination never waits on a decode.
- **Decoded when drawn.** A picture is decoded off the main thread only when a band on the Page showing
  holds it, sampled down to the width drawn; at most 8 stay decoded. The Page shows its blank space until
  then, never a spinner.
- **Monochrome.** The LP3's theme is black, white and greys, so a picture is drawn in greyscale. Line art
  (60% or more of a sample light and 30% or less mid-tones) in the dark theme is inverted, its paper lifted
  to the background, so an engraving reads as white lines on black; a photograph is never inverted.
- **Text stays text.** The placeholder is one character (U+FFFC) of the Spine item's text. A Place may sit
  at it, as at any line's start. It counts as no word, and is never in the text sent to OPDShelf (ADR 0011),
  which a Place's snippet, matched against Reader's own text, is not.

## Considered Options

- Alt text only, as before: no decode, no memory risk, but an illustrated Book loses what it is for, and
  Gutenberg's no-images Editions still lose the drop caps' letters.
- A picture as its own Page, never in the flow: simpler pagination, but a headpiece would part from its
  heading and every small figure would cost a turn.
- Decoding at parse time to size pictures: exact, but opening a 25 MB illustrated Book would decode every
  picture before its first Page, against ADR 0009's lazy open.
- Colour where the theme allows it: the SDK's theme has no colour tokens and LightOS is monochrome by
  design, so greyscale everywhere.

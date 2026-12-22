# Accessibility notes

How specific accessibility decisions were checked. Each entry records the
numbers, so a future change can be re-verified rather than re-argued.

## Contrast: rating badge on posters (#458)

`RatingBadge` (`core/designsystem/.../component/RatingBadge.kt`) draws amber
text `#FFCB6B` on a black scrim over a poster. The poster is not under our
control, so the check uses the **worst case**: a white poster.

Method (WCAG 2.x, relative luminance, sRGB linearised per channel):

- Amber `#FFCB6B`: L = 0.2126·R + 0.7152·G + 0.0722·B = **0.6503**.
- Scrim composited over white is `255 × (1 − alpha)` on each channel.
- Contrast = (L_amber + 0.05) / (L_bg + 0.05).

| Scrim (black alpha) | Over white → grey | Contrast vs amber |
|---------------------|-------------------|-------------------|
| 55% (before)        | #737373 (115)     | **3.16:1 (fails 4.5:1)** |
| 64%                 | #5B5B5B (91)      | 4.53:1 (floor)    |
| **70% (now)**       | #4D4D4D (77)      | **5.64:1**        |
| 100%                | #000000           | 14.0:1            |

WCAG AA needs 4.5:1 for the 11 sp label and 3:1 for the star icon (SC 1.4.11).
The scrim is theme-independent (the badge sits on the poster, not on the theme
surface), so light and dark produce the same ratio.

The numbers are asserted in `RatingBadgeContrastTest` (`commonTest`), which
computes the WCAG formula directly through the shared helpers in
`WcagContrast.kt`, rather than calling Compose's `luminance()`. The text and
scrim colours are `internal` constants in `RatingBadge.kt` so the test checks
the values the badge actually uses. There is no `contrast-check` tool in the
repo; the check is this unit test.

### Measured from rendered pixels (#469)

The formula above is arithmetic on the constants. `RatingBadgeRenderedContrastTest`
(`jvmTest`) renders the badge over synthetic backdrops, captures the pill, and
measures the pixels. Text ink is the brightest pixel of the pill's central
band; the background is the lightest tone covering at least 5% of that band,
so anti-aliasing does not count as background. Ratio is WCAG over those two.

| Backdrop (synthetic)           | Rendered background | Measured ink : background |
|--------------------------------|---------------------|---------------------------|
| White (the lightest)           | #4C4C4C (76)        | **5.73:1**                |
| High-frequency two-tone checker (2 px cells, white + black) | #4C4C4C under the white cells | **5.73:1** |
| Mid-grey #808080               | #262626 (38)        | 10.09:1                   |
| Black (the darkest)            | #000000             | 14.01:1                   |

The ink measured as `#FFCB6B` in every case. The checker's dark cells
composite to #000000 and are not the worst case, so the white-cell figure is
the one that counts. The rendered white-backdrop background is 76 (#4C4C4C),
one step darker than the 77 in the formula table above, because the 70%
alpha quantises to 179/255 when Skia composites it. The rendered figure is the
more favourable one, so the formula table stays a conservative bound.

Regression check: a temporary 55% scrim renders the white backdrop at #737373
and measures **3.16:1**, which fails. The same change fails the four
`RatingBadgeGoldenTest` goldens on the palette check. Both guards were
confirmed to fire before the scrim was restored.

### Golden

`RatingBadgeGoldenTest` records the badge over the white and black backdrops,
in light and dark themes (`rating-badge-{white,black}-{light,dark}.png`). The
goldens were recorded on macOS. Rendered on Linux (FreeType, Ubuntu 24.04
container, `-PgoldenReport`) they move 1.16% (black backdrop) and 0.94% (white),
all glyph edges, with no palette colour lost or gained; the tolerance is 1.5%.

### Real posters (#592)

Every number above is a synthetic backdrop. Real artwork is measured by
`RatingBadgePosterFixturesTest` (`jvmTest`), which draws `RatingBadge` at the
card's `TopEnd` corner over each image in a folder and samples it the same way.
It is opt-in and skipped in normal runs, because posters cannot be committed
(licence and size).

Two backdrop figures per poster, both against the amber ink:

- **Lightest** is the worst case for the text, and the one the test asserts
  against 4.5:1.
- **Darkest** is reported only.

Sampling on photographs uses a coarser rule than the synthetic tests. A backdrop
is a sliding 8-level box in red, green and blue (the lightest box that holds 2%
of the pill's band), because a photograph never repeats an exact colour. The
ink's own box is excluded. Anti-aliased glyph edges do not fill a box of their
own (see "Sampling rule check" below), but a single edge pixel can anchor a box
that the backdrop fills, and is then the tone that is read. The analytic bound still holds: over a pure
white poster the scrim gives #4D4D4D, which is 5.6:1, so no artwork is
lighter than that behind the 70% scrim. The sampler can still report a few levels above it
(see "Measured" below).

#### Measured (2026-12-22)

Measured with the sliding 8-level box (#1122), including the upward window for the darkest
tone (#1517). One run produced every figure here.

Pool: 110 distinct posters, the first 60 titles with a poster from TMDB
`/3/movie/popular` and the first 60 from `/3/movie/top_rated`, `w500`, `language=en-US`.
The two lists overlap and move over time, so another run draws a different pool. Files are
named `<tmdb-id>.jpg`, so a row traces to `themoviedb.org/movie/<id>`. The destination was a
new, empty folder outside the repo.

Across the pool the lowest lightest-backdrop ratio is 5.28:1, the median is
8.62:1 and the highest is 13.74:1. **None of the 110 falls below 4.5:1.**
The darkest search found a tone on every poster, and 27 of them reach pure black.

**15 posters read lighter than the scrim allows.** Behind a 70% black scrim no backdrop
channel can exceed #4D, yet these read up to #53, and ratios as low as 5.28:1. The
likely cause, not fixed here: a box is anchored at any pixel, so a lone glyph-edge pixel up to
7 levels above a flat backdrop tone qualifies on that tone's pixels. These rows are pessimistic
by up to that much. The darkest column is mirrored, so it can likewise read a pixel up to
7 levels below the tone that holds the share.

**Lightest set**: the five lowest lightest-backdrop ratios. They are chosen from the ranking,
not by whole-poster brightness, because only the region under the badge is sampled.

| TMDB id | Ink | Lightest backdrop | Lightest : ink | Darkest backdrop | Darkest : ink |
|---------|-----|-------------------|----------------|------------------|---------------|
| 13 | #FFCB6B | #53514D | 5.28:1 | #4C4C4C | 5.73:1 |
| 311 | #FFCB6B | #53514D | 5.28:1 | #4C4A4C | 5.86:1 |
| 14537 | #FFCB6B | #53514D | 5.28:1 | #4C4C4C | 5.73:1 |
| 1170608 | #FFCB6B | #535149 | 5.30:1 | #4B4C47 | 5.78:1 |
| 1623160 | #FFCB6B | #51514D | 5.32:1 | #2C0001 | 12.65:1 |

**Darkest set**: the five highest lightest-backdrop ratios.

| TMDB id | Ink | Lightest backdrop | Lightest : ink | Darkest backdrop | Darkest : ink |
|---------|-----|-------------------|----------------|------------------|---------------|
| 1480276 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 1400940 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 1003598 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 696374 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 244786 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |

<details>
<summary>All 110 posters, sorted by lightest-backdrop ratio</summary>

| TMDB id | Ink | Lightest backdrop | Lightest : ink | Darkest backdrop | Darkest : ink |
|---------|-----|-------------------|----------------|------------------|---------------|
| 13 | #FFCB6B | #53514D | 5.28:1 | #4C4C4C | 5.73:1 |
| 311 | #FFCB6B | #53514D | 5.28:1 | #4C4A4C | 5.86:1 |
| 14537 | #FFCB6B | #53514D | 5.28:1 | #4C4C4C | 5.73:1 |
| 1170608 | #FFCB6B | #535149 | 5.30:1 | #4B4C47 | 5.78:1 |
| 1623160 | #FFCB6B | #51514D | 5.32:1 | #2C0001 | 12.65:1 |
| 510 | #FFCB6B | #52504B | 5.37:1 | #000000 | 14.01:1 |
| 1437511 | #FFCB6B | #52504C | 5.37:1 | #4A4A49 | 5.92:1 |
| 936075 | #FFCB6B | #524E44 | 5.53:1 | #484131 | 6.75:1 |
| 637 | #FFCB6B | #4C4C4C | 5.73:1 | #0A0704 | 13.40:1 |
| 671 | #FFCB6B | #4C4C4C | 5.73:1 | #000000 | 14.01:1 |
| 634649 | #FFCB6B | #4C4C4C | 5.73:1 | #040305 | 13.73:1 |
| 1137888 | #FFCB6B | #4C4C4C | 5.73:1 | #0A0D0C | 13.02:1 |
| 1458099 | #FFCB6B | #4C4C4C | 5.73:1 | #202327 | 10.52:1 |
| 1567605 | #FFCB6B | #4C4B4A | 5.81:1 | #404242 | 6.75:1 |
| 278 | #FFCB6B | #4C4A48 | 5.88:1 | #49371C | 7.59:1 |
| 429 | #FFCB6B | #4B4A47 | 5.91:1 | #404142 | 6.82:1 |
| 680 | #FFCB6B | #524904 | 6.05:1 | #000000 | 14.01:1 |
| 1003596 | #FFCB6B | #464A3D | 6.07:1 | #080809 | 13.35:1 |
| 770156 | #FFCB6B | #3A4B4C | 6.11:1 | #093741 | 8.57:1 |
| 1311031 | #FFCB6B | #4E4739 | 6.13:1 | #010114 | 13.79:1 |
| 1481600 | #FFCB6B | #4C4740 | 6.14:1 | #3A3123 | 8.52:1 |
| 771 | #FFCB6B | #4F4705 | 6.26:1 | #001022 | 12.77:1 |
| 755898 | #FFCB6B | #474645 | 6.28:1 | #020202 | 13.84:1 |
| 255709 | #FFCB6B | #454647 | 6.31:1 | #040503 | 13.62:1 |
| 389 | #FFCB6B | #4E461B | 6.32:1 | #120806 | 13.18:1 |
| 1368337 | #FFCB6B | #494530 | 6.43:1 | #3F3625 | 7.93:1 |
| 1562642 | #FFCB6B | #4A4338 | 6.51:1 | #3A3129 | 8.48:1 |
| 1726 | #FFCB6B | #49413B | 6.66:1 | #000000 | 14.01:1 |
| 533535 | #FFCB6B | #4C4037 | 6.68:1 | #000000 | 14.01:1 |
| 274 | #FFCB6B | #414243 | 6.72:1 | #010201 | 13.86:1 |
| 598 | #FFCB6B | #4F400F | 6.76:1 | #463103 | 8.23:1 |
| 980431 | #FFCB6B | #533C32 | 6.80:1 | #01060E | 13.55:1 |
| 12493 | #FFCB6B | #49400E | 6.92:1 | #000000 | 14.01:1 |
| 40096 | #FFCB6B | #4C3B38 | 7.04:1 | #010000 | 13.99:1 |
| 1260649 | #FFCB6B | #443E34 | 7.06:1 | #040404 | 13.67:1 |
| 378064 | #FFCB6B | #2C4247 | 7.08:1 | #191817 | 11.83:1 |
| 19404 | #FFCB6B | #523A04 | 7.13:1 | #4A3002 | 8.17:1 |
| 99861 | #FFCB6B | #3C3E41 | 7.16:1 | #16191D | 11.76:1 |
| 1232449 | #FFCB6B | #383F41 | 7.16:1 | #1C2F3A | 9.23:1 |
| 496243 | #FFCB6B | #31403D | 7.25:1 | #00120F | 12.81:1 |
| 4935 | #FFCB6B | #303D4A | 7.40:1 | #040307 | 13.72:1 |
| 1584720 | #FFCB6B | #48372B | 7.54:1 | #1A0803 | 12.97:1 |
| 603 | #FFCB6B | #253E30 | 7.74:1 | #071409 | 12.58:1 |
| 1058424 | #FFCB6B | #34393B | 7.81:1 | #0A0C0C | 13.08:1 |
| 772 | #FFCB6B | #2A3940 | 7.97:1 | #000000 | 14.01:1 |
| 372058 | #FFCB6B | #183A47 | 8.07:1 | #0F1830 | 11.73:1 |
| 872585 | #FFCB6B | #49310B | 8.11:1 | #090101 | 13.78:1 |
| 791523 | #FFCB6B | #2D373B | 8.14:1 | #0F1F32 | 11.10:1 |
| 1117898 | #FFCB6B | #39342D | 8.22:1 | #000404 | 13.74:1 |
| 1389765 | #FFCB6B | #38342E | 8.25:1 | #100E0A | 12.86:1 |
| 617126 | #FFCB6B | #223540 | 8.48:1 | #0C2939 | 10.06:1 |
| 1181678 | #FFCB6B | #3E3107 | 8.50:1 | #221200 | 12.13:1 |
| 129 | #FFCB6B | #1C363C | 8.53:1 | #142B31 | 9.87:1 |
| 656908 | #FFCB6B | #412E24 | 8.54:1 | #070303 | 13.69:1 |
| 1632181 | #FFCB6B | #24343F | 8.55:1 | #142739 | 10.16:1 |
| 424 | #FFCB6B | #313131 | 8.68:1 | #000000 | 14.01:1 |
| 1383731 | #FFCB6B | #322F2E | 8.86:1 | #090C0C | 13.10:1 |
| 620249 | #FFCB6B | #252F35 | 9.11:1 | #06162A | 12.12:1 |
| 1007757 | #FFCB6B | #2A2E2B | 9.19:1 | #07100B | 12.87:1 |
| 24428 | #FFCB6B | #252F2D | 9.20:1 | #050C0F | 13.14:1 |
| 667257 | #FFCB6B | #132F3D | 9.33:1 | #031C28 | 11.67:1 |
| 1515392 | #FFCB6B | #1A2F2B | 9.43:1 | #102727 | 10.44:1 |
| 155 | #FFCB6B | #1C2D32 | 9.52:1 | #000205 | 13.86:1 |
| 438631 | #FFCB6B | #1F2D2C | 9.53:1 | #1B2929 | 10.03:1 |
| 1621552 | #FFCB6B | #232B31 | 9.58:1 | #110906 | 13.15:1 |
| 27205 | #FFCB6B | #132C34 | 9.74:1 | #000000 | 14.01:1 |
| 1765072 | #FFCB6B | #2C2820 | 9.78:1 | #0A0A07 | 13.22:1 |
| 1559982 | #FFCB6B | #2D2318 | 10.26:1 | #060606 | 13.51:1 |
| 346 | #FFCB6B | #242321 | 10.47:1 | #010101 | 13.92:1 |
| 1263337 | #FFCB6B | #1F2221 | 10.70:1 | #0F161B | 12.17:1 |
| 299534 | #FFCB6B | #1F1F23 | 10.96:1 | #000000 | 14.01:1 |
| 687163 | #FFCB6B | #211D17 | 11.18:1 | #000000 | 14.01:1 |
| 1417487 | #FFCB6B | #131E2E | 11.18:1 | #051127 | 12.55:1 |
| 299536 | #FFCB6B | #0E1F2B | 11.21:1 | #00030C | 13.75:1 |
| 1300968 | #FFCB6B | #1E1C1D | 11.30:1 | #070C12 | 13.09:1 |
| 1218925 | #FFCB6B | #151E1B | 11.36:1 | #040809 | 13.42:1 |
| 157336 | #FFCB6B | #171C1F | 11.46:1 | #030810 | 13.39:1 |
| 1630423 | #FFCB6B | #201A10 | 11.51:1 | #040404 | 13.67:1 |
| 1301248 | #FFCB6B | #2D1404 | 11.54:1 | #180801 | 13.04:1 |
| 693134 | #FFCB6B | #22140F | 11.92:1 | #140909 | 13.06:1 |
| 940009 | #FFCB6B | #1A1413 | 12.14:1 | #000104 | 13.92:1 |
| 1891 | #FFCB6B | #181211 | 12.36:1 | #060101 | 13.83:1 |
| 1419406 | #FFCB6B | #111211 | 12.52:1 | #020202 | 13.84:1 |
| 539 | #FFCB6B | #0A121B | 12.56:1 | #000005 | 13.98:1 |
| 807 | #FFCB6B | #160F0F | 12.63:1 | #010404 | 13.73:1 |
| 969681 | #FFCB6B | #04111F | 12.67:1 | #030000 | 13.95:1 |
| 324857 | #FFCB6B | #0A1013 | 12.77:1 | #040307 | 13.72:1 |
| 986056 | #FFCB6B | #140E09 | 12.77:1 | #080504 | 13.55:1 |
| 120 | #FFCB6B | #0F0E09 | 12.88:1 | #010100 | 13.93:1 |
| 1153576 | #FFCB6B | #060D21 | 12.88:1 | #000110 | 13.84:1 |
| 1381273 | #FFCB6B | #110D0A | 12.90:1 | #070302 | 13.69:1 |
| 1560520 | #FFCB6B | #080D14 | 12.99:1 | #000003 | 13.99:1 |
| 122 | #FFCB6B | #0C0A07 | 13.19:1 | #000000 | 14.01:1 |
| 1339713 | #FFCB6B | #0C0904 | 13.26:1 | #000000 | 14.01:1 |
| 1423191 | #FFCB6B | #0B0906 | 13.26:1 | #000001 | 14.00:1 |
| 121 | #FFCB6B | #0D0804 | 13.29:1 | #000000 | 14.01:1 |
| 1286656 | #FFCB6B | #080808 | 13.36:1 | #000000 | 14.01:1 |
| 497 | #FFCB6B | #070404 | 13.62:1 | #040203 | 13.80:1 |
| 12477 | #FFCB6B | #060400 | 13.66:1 | #000000 | 14.01:1 |
| 238 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 240 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 423 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 550 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 769 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 11216 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 244786 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 696374 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 1003598 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 1400940 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |
| 1480276 | #FFCB6B | #040302 | 13.74:1 | #000000 | 14.01:1 |

</details>

#### Sampling rule check (#627, #1122)

The photograph rule is a sliding window: a backdrop tone is a pixel whose 8-level box in
red, green and blue (`p - 7 .. p` per channel) holds at least 2% of the pill's band.
The lightest such pixel is reported. The window replaces the fixed buckets of #627, which
represented each bucket by its median pixel and split patches at fixed edges.
`RatingBadgeSamplingRuleTest` (`jvmTest`) measures both on a synthetic band: a gradient from
40 to 120 levels, grain of 0, 4 or 8 levels, anti-aliased glyph pixels over 15% of the band,
and a light patch of 0 to 5% of the band at tone 200. The truth is the lightest tone that an
8-level grey window covers with the row's share, glyph pixels excluded. The full grid is in
the test's standard output.

| Rule (2% share, no patch)           | Read against the truth |
|-------------------------------------|------------------------|
| Buckets, shift 3 (the old rule)     | up to **9 levels under** (grain 4); 0 flat, 4 at grain 8 |
| Sliding box, 8 levels (shipped)     | **0 under, at every grain** |
| Sliding box, 4 levels               | up to 7 under |
| Sliding box, 16 levels              | 0 under, but reads **above** the truth in 7 rows |

| Rule (2% share, patch of 2% or 3%)  | Patches the truth counts (>= 180) that the rule misses |
|-------------------------------------|---------------------------------------------------------|
| Buckets, shift 3                    | 1 of 2 (3% at grain 4: read 114 against 204) |
| Sliding box, 8 levels (shipped)     | **0 of 2** |
| Sliding box, 4 levels               | 1 of 2 |

At 5% share the sliding box matches the truth in every no-patch row. Across the whole 5% grid the
buckets read up to 11 levels under the truth.

"Over the truth" is the glyph failure: anti-aliased ink counted as backdrop. It appears at 16
levels (a box wide enough for a glyph's intermediate tones to fill it), and is absent at 8,
the widest width tested with no glyph counted at 2%.

What these numbers do and do not show:
- The truth uses an 8-level grey box, the same geometry as the sampler's 3-D box on a grey
  band. So the match is a check that the implementation is right, not an independent measure
  of how well it does on coloured artwork. Real posters are the independent check; see "Measured" above.
- A 1% or 2% patch is still not counted at 2% share: once its glyph pixels are removed it holds
  fewer than the 16 cells of 800 that 2% needs. That is the share, not the window, and it is unchanged.
- Cost (JVM test only, 800 px, warm): sliding box 0.93 ms per band, the bucket rule 1.08 ms.
  The rule runs in tests only; no app card samples, so there is no per-card cost in the app.

Decision: the sliding 8-level box **replaces** the buckets for the photograph test. Behind
the 70% scrim no backdrop composites lighter than #4D4D4D, which is 5.6:1 against the ink.
A reading above that is the sampler's error, and it makes the figure pessimistic (see
"Measured" above).

A sliding window in one luminance channel was tried first and rejected: anti-aliased ink
lies on a line in colour space, and projected onto luminance its pixels stack up and read
184 against a true 120. Matching in three channels keeps them apart.

#### How to run it

Fetch the fixtures into a folder **outside the repo**. `/poster-fixtures/` is
gitignored in case one is placed there anyway:

```bash
export TMDB_READ_TOKEN=...   # or TMDB_API_KEY=... (v3 key); neither is printed
scripts/a11y/fetch-rating-badge-posters.sh "$HOME/muviss-posters" 60 popular
scripts/a11y/fetch-rating-badge-posters.sh "$HOME/muviss-posters" 60 top_rated
```

Then run the test with the folder's absolute path. `MUVISS_POSTER_DIR` is a
declared input of every `jvmTest` task (`muviss.kmp.library`, #629), and while
it is set the task is never up to date or restored from the build cache. So
setting it re-runs the test after a skipped run, and so does editing the
fixtures in the same folder; no `--rerun` is needed.

```bash
MUVISS_POSTER_DIR="$HOME/muviss-posters" \
  ./gradlew :core:designsystem:jvmTest --tests '*RatingBadgePosterFixturesTest*'
```

The per-poster table is in the test's standard output, in
`core/designsystem/build/test-results/jvmTest/TEST-*RatingBadgePosterFixturesTest*.xml`.
Without `MUVISS_POSTER_DIR` the test is skipped. A set path with an empty or
missing folder fails rather than passing.

**How the numbers stay current (#628).** The poster set is licensed artwork
that cannot be committed, and no CI job has a poster bucket, so the test runs
on a maintainer's machine and nowhere else. The decision is to accept that
snapshot and make the gap visible, not to hide it: a pull request that changes
`RatingBadgeScrim`, the amber ink or the palette either re-runs the test above
and updates the "Measured" date and figures in this file, or says in its body
that it was not re-run and why. `pull_request_template.md` asks the question.

The gate was checked against a white poster with a temporary 55% scrim: the
lightest backdrop measured **#737373 at 3.16:1** and the test failed, the same
figure as the synthetic check above. The scrim was restored to 70% afterwards.

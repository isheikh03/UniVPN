# UI and UX guidelines

## Identity

The logo is an open "U" with a line in its opening, close to a power symbol. The Connect control uses the same shape: open while disconnected, turning while connecting, and a closed ring when connected. Its color says what a click does (blue connects, red disconnects); the words below it say the status, with "Connected" in green. After changing the logo in `Icons.kt`, run `./gradlew :app:renderIcon`.

## Tokens

All colors and text styles are in `design/Theme.kt`. Screens use names such as `Uni.colors.muted`, never literal values.

- **Color:** ink-gray neutrals and one blue accent. Green, amber and red mean good, caution and problem. Buttons are colored by what they do: blue goes ahead, red ends or deletes something, and no button is green.
- **Type:** Inter for text, Inter Display for titles, with fixed-width digits so timers don't jitter.
- **Contrast:** text pairs must reach 4.5:1 in both themes. `SafetyTest` checks this.

## Layout

Fixed sidebar and one scrolling page. Cards have a thin border and no shadow. Minimum window size is 900 by 620.

Cards stand below each other, in one column up to 1100 wide, on every page except these two:

- **Dashboard**, up to 1400 wide. From 720 on, the status is at the left; at the right are the profiles, with the recent connections below them. From 1200 on, the button is bigger and more recent connections are listed.
- **VPN Profiles**, up to 1400 wide: the list, and beside it the details.

A page that can't fill the window stands in the middle. `design/Layout.kt` has the sizes, and `Columns`, which moves the sections of the Dashboard without rebuilding them, so nothing typed is lost while resizing.

## Behavior

- Labels sit above fields, and optional fields say so. Errors replace the help text below the field.
- Show a feature as unavailable instead of offering a control that does nothing.
- Color never carries meaning alone; it always comes with a word or icon.
- The Dashboard lists every profile in a fixed order: favorites, then names. Using a profile never moves it. Search and filters appear from six profiles on.
- While a VPN runs, only the "Switch" button in a row acts, so a stray click never ends a connection. If the other profile can't connect on this computer, the current connection is kept.
- "Reduce motion" removes all animation.
- Ctrl+1 to Ctrl+8 open the sidebar pages, Ctrl+N starts Add VPN, and Ctrl+Q quits.

## Guides

The text of the User Guideline page is in `model/Guides.kt`. Examples use the exact field labels and placeholders stand in parentheses. `GuideTest` fails if a label, a value or a sample file would be refused by the application. A guide says under "Good to know" what doesn't work and what was never tried with the real product.

## Wording

Say what happened and what to do next, in plain words. Buttons name the action: "Delete profile", not "OK".

## Reviewing

`./gradlew :app:test` draws every page in both themes to `app/build/screenshots`.

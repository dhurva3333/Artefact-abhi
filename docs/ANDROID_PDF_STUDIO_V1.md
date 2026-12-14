# Android PDF Studio V1 — Integration Plan

## Product decisions

- Artefact's existing Android application is the product and release target.
- Preserve the current Jetpack Compose visual language, navigation, viewer layout, controls, and interaction patterns. Add inspector capabilities as native Artefact screens/panels rather than replacing the UI with the PDF Inspector prototype.
- Keep the existing Rust PDF engine and UniFFI mobile bridge as the single source of truth for parsing, object identity, edits, history, and saving.
- Do not add PDFBox as a second document engine and do not import the desktop egui UI.
- Keep the app offline-first. Do not add network permissions or remote processing as part of this work.

## Current baseline verified

- Android Gradle configuration builds the `artefact-mobile` Rust crate and generates Kotlin bindings with UniFFI.
- Android ABI defaults are `arm64-v8a,x86_64`; minimum Android API is 29.
- The CI workflow runs Rust formatting, Clippy and mobile-crate tests, plus Android `assembleDebug` and unit tests for `arm64-v8a`.
- The engine already has content parsing, COS object representation, rendering/inspection, edit operations, undo/redo and incremental-save foundations.
- The existing app has an established Compose UI and a large `AppViewModel`; integrations must fit existing state and lifecycle ownership rather than introducing a parallel document controller.

## UI integration direction

1. Keep the current Artefact home, document tabs, viewer, toolbars, sheets, dialogs, typography, colors, spacing and icon system.
2. Add an Inspector entry point in the existing document-viewer tool surface.
3. Present the element hierarchy using Artefact's existing Compose components and visual tokens. Selection in the tree and on-page overlays must share one stable engine object identifier.
4. Use a bottom sheet or existing inspector panel pattern for element properties and supported actions; do not reproduce PDF Inspector's independent app shell.
5. Raw content-stream operators are read-only diagnostics in V1. Do not imply every operator or PDF construct is independently editable.
6. Preserve existing viewer gestures and accessibility semantics; inspector gestures must not steal page navigation or text selection.

## V1 capability scope

- Inspect page text, images, paths and supported drawing objects.
- Navigate a page-element hierarchy and synchronize selection with page overlays.
- Show raw content-stream operators for diagnostics.
- Edit only object types and properties for which the Rust engine exposes safe, tested operations.
- Support existing undo/redo and save-as-copy flows; do not create a second history or save implementation.
- Keep expensive parsing and analysis off Android's main thread and expose cancellation/progress where work can be long-running.

## Upstream PdfCraft delta review

The fork is 44 commits behind `storytold/pdfcraft` at the comparison baseline, but the compare endpoint reports changes in only nine files. Candidate changes require review and tests before porting:

- `crates/export/src/flow.rs`: better paragraph joining, sentence-ending and split list-marker handling; likely relevant to text extraction/export correctness.
- `crates/forms/src/af/script.rs`: more robust JavaScript whitespace/comments/line-continuations and first-call parsing for Acrobat form helpers.
- `crates/js/src/xfa/globals.rs`: closer XFA field-event semantics and document event target properties.
- `crates/optimize/src/form_actions.rs`: safer resolution of chained indirect references and action arrays when discarding form actions.
- Remaining changed files are tests or print-sheet metadata/tests and must be assessed in their crate context.

No bulk merge or cherry-pick is approved by this plan. First compare each candidate against Artefact's corresponding implementation and dependency/API differences; port only changes that apply cleanly and add regression tests.

## First implementation landed on the integration branch

The initial Android slice adds a read-only Page Inspector to the existing More sheet. It currently lists text paragraphs from `text_paragraphs` and raster images/grouped Form artwork from `page_images`, and selecting a visible item closes the sheet, scrolls to its page region and draws a selection outline in the existing page overlay.

The first slice uses page-local type/ordinal identifiers (for example, text paragraph 3 or image 2), not permanent COS object IDs. The inventory and selection are invalidated when the document generation changes. It does not yet expose vector paths, raw content-stream operators, nested Form descendants, or new edit actions. Those remain follow-up work and must be added through the existing Rust engine/history/save path.

## Implementation sequence

1. Map the existing Artefact Compose viewer and its state/events to the existing Rust inspection APIs.
2. Define a stable inspector DTO over UniFFI, including page index, object identifier, object kind, bounds, parent/child relationships and supported actions.
3. Implement the read-only inspector tree and synchronized page selection.
4. Add property inspection and operator diagnostics.
5. Wire only already-supported Rust edits through the existing history/save path.
6. Review the selected PdfCraft upstream fixes and port individually.
7. Validate Rust tests, Android unit tests, arm64 build, install/run on a physical Android device, save/reopen behavior, large-file responsiveness and memory use.

## Acceptance gates

- Existing Artefact UI and core viewer workflows remain intact.
- No PDFBox document engine or desktop-only UI dependency is added to the Android app.
- Inspector tree selection and page overlay selection remain synchronized after page changes, edits, undo and redo.
- Unsupported constructs are visibly read-only; no false claim of complete PDF structure editing.
- Edits survive save, close and reopen; original input remains unchanged when using save-as-copy.
- Rust work is not performed on the Android main thread.
- `arm64-v8a` APK builds and runs on a physical Android device.
- CI and device-test evidence is recorded before calling the feature complete.

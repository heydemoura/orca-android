<p align="center">
  <img src="docs/orca-mobile.svg" width="128" height="128" alt="Orca Mobile icon: an orca leaping out of 3D print layers">
</p>
<h1 align="center">Orca Mobile</h1>
<p align="center"><b>OrcaSlicer in your pocket.</b> Slice, paint and send 3D prints from an Android phone.</p>
<p align="center">
  <a href="LICENSE"><img alt="License: AGPL-3.0" src="https://img.shields.io/badge/license-AGPL--3.0-2ED9C7"></a>
  <a href="https://github.com/OrcaSlicer/OrcaSlicer/releases/tag/v2.5.4"><img alt="OrcaSlicer 2.5.4" src="https://img.shields.io/badge/OrcaSlicer-2.5.4-0C1D2D"></a>
  <img alt="Android 9+" src="https://img.shields.io/badge/Android-9%2B-00AAAC">
  <img alt="Status: early preview" src="https://img.shields.io/badge/status-early%20preview-F2A93B">
  <img alt="Tested on Creality K1 Max with CFS" src="https://img.shields.io/badge/tested%20on-K1%20Max%20%2B%20CFS-163446">
</p>

Orca Mobile is an Android port of [OrcaSlicer](https://github.com/OrcaSlicer/OrcaSlicer) (v2.5.4) built for phones.
It is not a remote control for a desktop: it runs Orca's real slicing engine (`libslic3r`) on the phone, with
Orca's bundled printer, filament and process profiles, behind a touch-first Jetpack Compose UI and a GLES 3 viewer.

* **Open models** (STL, STEP, OBJ, 3MF, AMF) from the phone or straight from another app, and lay out several plates.
* **Edit and paint**: move, rotate, scale, cut, arrange; paint filament colours, supports, seams and fuzzy skin.
* **Slice with Orca's own presets**, multi-material included, and check the G-code layer by layer.
* **Send it to the printer** over the network (Klipper/Moonraker, OctoPrint, PrusaLink, Duet, Bambu Lab) and watch
  it print.

## Status

> [!NOTE]
> **Early preview (0.46.1).** It works end to end, from opening a model to a finished print, but it is young:
> there is no Play Store listing yet. **Download the APK from [Releases](https://github.com/heydemoura/orca-android/releases/latest)**
> (arm64 phones) and allow installing from your browser or file manager when Android asks.

> [!TIP]
> **Tested on a real printer: a Creality K1 Max with the CFS** (Creality Filament System), driven from a
> Samsung Galaxy Z Fold 6. Models were sliced on the phone, sent from the app and printed.
>
> Because the app runs OrcaSlicer's own engine with all of its bundled profiles, it **should work with any
> printer OrcaSlicer supports**. Only the K1 Max has been tried on real hardware so far, so reports from other
> printers are welcome.

**Supported**

| | |
|---|---|
| Phones | Android 9 or newer, arm64 (an x86_64 build exists for emulators). Upright or sideways. |
| Printers | Every printer, filament and process profile bundled with OrcaSlicer 2.5.4, plus presets brought in from the desktop. |
| Model files | STL, STEP, OBJ, 3MF (with painting, parts, modifiers and project settings) and AMF. G-code opens into the preview. |
| Sending prints | Klipper/Moonraker, OctoPrint, PrusaLink, Duet, and Bambu Lab printers in LAN Only and Developer Mode, over the local network. |
| Printer page | Status, progress, pause, resume, cancel, the files on the printer, and the print followed in the notifications until it ends, for all five. Temperatures, fan, speed and moving the head on all but PrusaLink; flow and emergency stop on Klipper, OctoPrint and Duet; the camera for all, except the bigger Bambu Lab printers; the spools in an AMS; macros with their values on Klipper and Duet; the console on Klipper, OctoPrint and Duet; the print history, the spools in a CFS or similar unit and Spoolman on Klipper. While nothing prints, a page to control the printer by hand: with the Z offset, its test with a sheet of paper, and the bed measured and shown on Klipper. |
| Multi-material | Up to 16 filament slots, painted colours, prime tower and purge volumes, as on the desktop. |
| Projects | Saved on the phone, and shared or exported as 3MF files the desktop opens. |

**Not supported yet**

* Creality Print on stock firmware, and ElegooLink. Bambu Lab printing is new and **has not been tried on a real Bambu Lab printer yet**.
* A few desktop tools (the desktop's account sync and some of its helpers, among others). The full list is under [Not there yet](#not-there-yet).

## What works

* **Models**: STL, STEP, OBJ, 3MF and AMF; several per plate. Tap to select, long-press and drag to move. Files can be
  added from inside the app or opened from another one ("Open with", "Share"): they land on the plate that is
  already there. A file that holds several models gives one model each; G-code files open straight into the preview.
* **Editing a model** (the tool row under a selected model): move, rotate (steps, any angle about X/Y/Z, lay a
  face flat, auto-orient), scale (percent, exact size in mm, each axis on its own, mirror), cut with a plane
  square to X, Y or Z (keep either or both halves), duplicate, arrange. Auto-orient is Orca's own, except that
  faces hidden between the parts of one model are left out, so a part resting on another is not taken for an
  overhang (`outer_mesh` in `native/jni/orcacore.cpp`).
* **Connectors on a cut**: pegs on one piece with holes in the other (round, square or hexagonal, straight or
  tapered), or holes in both and dowels put on the plate as models of their own. Size, depth and the gap around them
  can be set. The app places them, or you tap them on and off a drawing of the cut face. One is only accepted where
  there is solid material all round it, so a hole never comes out of the side or into a cavity. The cut face is made
  again with the holes in it, so every piece stays one closed mesh (`cutJoints`, `add_joints`).
* **Snaps and dovetails**: split pegs that bend together and click into their holes, or tongues along the whole cut
  face that slide into slots in the other piece: one or several side by side (width, depth, gap, which way they run, and
  a tap to move them), straight or tapered along the way, so that the pieces wedge tight at the end of it. A dovetail is made with the same exact booleans (CGAL) the desktop has, and refused where it wouldn't have walls.
* **STEP files**: read by the desktop's own reader and meshed once, when they come in, with the desktop's default
  fineness (0.003 mm); each solid is a part. A file that would come to more than 1.5 million triangles is meshed
  more coarsely until it doesn't (`importStep`).
* **Cuts at an angle** (Cut, Tilt and Turn): the plane leans about the middle of the model, by finger or by typed
  degrees, with pegs or dowels square to the cut face. The top piece of such a cut is put down standing on it.
* **Taking a model apart** (Cut, Take apart): into models of their own (its parts, or the pieces that don't touch each
  other) or into parts of the same model. Every piece stays where it was; one that stood on another is put beside it.
  Up to 60 pieces (`splitMesh`).
* **Pieces keep what the model had**: what is painted on a model (colours, supports, seams, fuzzy skin) stays where it
  was on the pieces of a cut and on a model taken apart (`paint_pieces`), and so do layer heights drawn by hand, height
  ranges, and the shapes, text and drawings added in the app, each on the pieces it reaches into. Raised text and drawings a cut goes through are cut with the
  model: each piece keeps its share of the letters, as a drawing from then on. The new cut face is unpainted.
* **Assembly** (More): the models of every plate put together, off the plates. **Spread** draws them, and the parts of each,
  apart to see how they go together. A tap picks a model: it is moved by steps along X, Y and Z or by hand (long-press and drag), turned by
  steps, or **joined** to another by tapping a face of each: they come to lie on each other, middle on middle, and it can then be
  turned about that spot or moved off it. Undo, and a button that puts everything back to how it stands on the plates. The pieces of a cut, and of
  a model taken apart, are in their place there from the start. None of it changes the plates or the print, no plate has to be
  sliced again for it, and it travels in the project's 3MF file the way the desktop keeps it, both ways (`Assembly.kt`, `AssemblyScreen.kt`).
* **Moving a part of a model** (Model settings, the part, Size and place): drag it with a finger or set its place, turn and
  size, tap another part to go on with that one, or take a part out. What is painted or written on a part goes with it, and the
  others stay where they are. The model's files are written anew when it is done (`splitMesh` with `moves`). Undo brings the
  model back as it was, step by step, where it stands by then: in the message, and later in Model settings.
* **Measure** (More, or the ruler in the assembly view): tap a corner, an edge, the rim or wall of a hole, or a face for its
  length, diameter or area; tap a second one, on the same model or another, for the distance between them, along X, Y
  and Z too, and the angle. Two holes are measured from middle to middle and from rim to rim. It is Orca's own measuring
  (`Measure.hpp`, called from `measure` in `native/jni/orcacore.cpp`), on the models as they are sized and put together.
* **Slice all plates** (More): every plate that isn't sliced yet, one after the other, with what came of each on one
  list and all of them uploaded with one button (never started). A plate stays sliced until it or a setting changes.
  A plate with a model that doesn't fit the printer isn't sliced, as on the desktop.
* **Several filaments**: up to 16 filament slots, each with its own Orca preset, colour and edits. A model prints
  with one slot, and each of its **parts** can have its own. Parts come from the file (multi-part 3MF) or from
  joining files drawn to fit together (pick them together and answer "One model", or "Add a part from a file").
  **Colours painted on a model** in its 3MF are kept (as are painted supports, seams and fuzzy skin): each painted
  colour prints with the slot chosen for it, and all of it can be changed with the brush.
  A file that needs more filaments than are loaded gets them added, in the file's own colours where it has them.
* **Painting on a model** (the brush on a selected model): filament colours, where supports go and where they
  must not, where the seam goes, and where the skin is fuzzy. It is Orca's own painting engine
  (`TriangleSelector`), with a brush sized in mm (a ball that follows the surface round an edge, or a flat disc
  that stays on what faces you), a fill that stops at edges (and, for colours, at other colours), a band between two
  heights all the way round the model, "support every overhang", filling small gaps, undo and redo. The band is shown
  striped before it is painted: it is dragged on the model, set with a slider or typed in mm. **Look inside** cuts the
  model open across the way it is looked at, to paint the walls of a cavity; the brush leaves what is cut away alone. The model is alone on the screen meanwhile and can be turned to be seen
  from underneath; a finger on it paints, a finger beside it turns the view, two fingers move and zoom. What is
  painted is saved next to the model in a small `.orcapaint` file and never changes the file the model came from.
  Painting supports switches supports on for the painted areas only, as the desktop does.
* **Multi-material settings** (Process → Multi-material): prime tower (on the plate, long-press to drag it; one that comes out bigger than planned is moved in by itself), purge
  volumes per filament pair (Orca's own, each editable) and their multiplier, flushing into infill or supports,
  which filament prints supports, walls, infill and so on, order of changes, ooze prevention, the printer's side
  (shared nozzle, manual filament change, change G-code and times), and the desktop preference that lets
  filaments with unlike temperatures print together.
* **Supports** and **fuzzy skin** have pages of their own that show the rows the desktop tabs would show for the
  current choices. **Variable layer height** is per model (Layers tool): either from
  the shape (Orca's adaptive layers with a quality slider and smoothing, drawn as a graph) or **by hand**: drag on
  the graph, up for thicker layers and down for finer ones, or type a height, a layer height and how far the change
  reaches. The height you are at shows as a plane on the model. Smooth, Make even and Undo are there too. Layers stay
  within what the printer allows, the first layer keeps its own height, and what you drew stretches with the model
  when you resize it.
* **Settings of one model** (the sliders on a selected model): a model can print with settings of its own in
  place of the process's, each of its parts with settings of its part, and a stretch of its height (a **height
  range**, from and to in mm) with a layer height and settings of that stretch. Any setting Orca takes per object
  or per part can be added (the common ones first, the rest by heading or search) and taken away again. What a
  3MF says about a model comes with the model: its own settings and those of its parts, its height ranges, and
  the volumes in it that are not printed: **modifiers** (the model prints with the modifier's settings, or
  filament, where the two overlap), negative parts (cut out of the model), support blockers and enforcers, seam
  shapes. They are listed with what they do, each with a switch, a modifier's settings can be changed, and they
  show see-through on the plate while the model is selected. They can be **dragged, resized, turned, renamed, given
  another job or removed**, like the ones made in the app (below). Copies keep all of it; so do the pieces of a cut:
  the settings, the height ranges and the shapes that reach into them. The top piece of a cut at an angle is put down
  leaning another way than it stood: its height ranges come along as modifiers that lean with it. The desktop keeps this in its object list; here it is one sheet per model.
* **Shapes made in the app** ("Add a shape" in that sheet): a box, a cylinder, a sphere, a cone, a hexagon, a wedge or
  **a shape from a file** (STL, OBJ, STEP, 3MF) added to a model as a modifier, a cut-out (negative part), a support
  blocker, a support enforcer or a **seam shape**, which puts the seam where it crosses the wall: in its middle, at its
  left or right end, or anywhere but there (Orca's Precise Seam). **Drag it with a finger**, over the plate or up and
  down; drag text over the model and it turns with the face under it. Form, size, place and turn are in a panel
  below, with the model in view and free to look around: a tap on another shape takes that one. What a shape does, its
  form and its name can be changed at any time. Sizes and
  distances are in millimetres as printed (a side is called by the plate axis it runs along), the height is
  measured up from the plate, and a typed number is taken as it is. Afterwards it belongs to the model: it turns,
  resizes and is copied with it, and stays where it is when a part is added. Adding an enforcer to a model that
  prints without supports switches them on for that model alone, only where they are asked for.
* **Text and drawings**: words in any font of the phone, or one you bring in (TTF, OTF), and SVG drawings, raised on
  a model, engraved in it, or as a model of their own. Choose the words and the size, then tap the face where they go:
  they stand upright on it, and can be moved, turned, resized and reworded later. Raised ones can print in a filament
  of their own. The height of text is that of a capital letter, in millimetres. An SVG opened like a model becomes a
  2 mm thick plate of the drawing. A drawing in several colours can print **in its colours**, on a model or as one: each colour gets the
  filament that comes closest or a new one, colours can be left out (a white background, say), and which filament a
  colour prints with can be changed later. Only what is seen of a colour is printed, so the pieces lie side by side; more
  than 16 are brought down to 16
  (`drawing_inks`). Letters are shaped by Orca's own emboss code (`artMesh`, `add_made_shape`).
  With "Follow the surface" they bend round the model: along the line round it at the height of the text, level on a
  tapered cup, round corners, and up and down with the surface too, equally deep or raised all over, a drawing in its colours with
  each colour bent alike (`wrapArt`). They are bent
  again whenever they are moved, sized, turned or changed. Text longer than the way round is refused with both lengths.
* **Profiles**: every printer, filament and process preset OrcaSlicer ships (`PresetBundle`), bed types included.
  Each preset has a short list of the settings people change on a phone, and "All settings" for the rest;
  changes are kept as overrides on top of the preset, are used for slicing as they are, and can come along
  when another preset is picked.
* **Presets of your own**: the changes made to a printer, filament or process can be saved under a name ("Save"
  at the foot of a settings page), into the preset of the user's they were made on or as a new one. They are
  Orca's own user-preset files (`<data>/user/default/…`: only what differs from the preset they are built on),
  written and read by Orca's own code, so they travel both ways. "Share" gives the JSON file that the desktop's
  File → Import → Import configs takes. "Bring in presets" (More → Your presets, the preset lists, the printer list of
  the first run, or "Open with" from another app) reads what the desktop exports: single preset files, printer
  bundles (`.orca_printer`), filament bundles (`.orca_filament`) and the zips of printer, filament and process
  presets. Each preset goes in with the profiles of the brand it is built on, so one file can hold presets for
  several; one that is brought in again replaces the preset of that name; what could not be taken is listed with
  the reason. A bundle is taken apart into plain presets that can be edited here (the desktop keeps them
  read-only, in a folder for each bundle). The user's printers are on top of the printer list, built on one of
  Orca's or made from scratch; their filaments and processes are under "Yours" in the lists of the printers they
  suit. A preset that is deleted while in use leaves the plate with the preset it was built on.
* **The settings in a 3MF project**: a project of OrcaSlicer or Bambu Studio carries the settings it was saved
  with. The desktop takes them whole, printer included. Here the printer stays the user's, and the app works out
  what the project comes to on it (`projectPlan` in `native/jni/orcacore.cpp`): for the process and for each
  filament the plate uses, the project's own preset where this printer has it (or the one it was built on), else
  its namesake for this printer, else the nearest there is (same layer height, same material), with what the
  author had changed on top as edits. A dialog shows all of it before anything changes, either half can be left
  out, and it only comes up when taking the project would change something. A slot that already holds the
  project's material keeps its preset, and so does a process of the user's own that is in use at the project's
  layer height. Never taken from a project: printer settings, custom G-code and post-processing scripts (a file
  from somewhere should not put commands into a print unseen), and the build plate unless the project was saved
  for the same printer model. What was left out is said in the dialog.
* **Projects** (the title of the plate screen, or More → Projects; `Projects.kt`, `ui/ProjectsSheet.kt`): a plate
  (or several, see below) can be kept under a name with everything that makes it: its models where they stand,
  what was painted and set on them, the printer, the filaments with their colours and edits, the process with its
  edits, and the place of the prime tower. From then on the project is written as it changes (there is no Save),
  and the plate that was open is the one the app starts with. The list shows each project with a picture of its
  first plate drawn by the engine, how many models and plates it has, when it last changed, and the printer it
  was made for when that is not the one in use. A project is opened, renamed, duplicated and deleted from there, and moved to a folder
  (a folder is there as long as a project is in it; it can be renamed, put in another folder, joined with one, or have its projects
  taken out; six levels deep at most). The list is sorted by last change, name, age or printer, and can be searched by name, folder and
  printer, through all folders at once. "New project" is an empty plate with
  the printer, filaments and settings left as they are; a plate that is no project yet is asked about before it
  makes way. A model file is kept once however many projects use it, and goes when nothing does. A project whose
  printer preset has been removed since opens with the printer in use. How the printer is reached, the user's
  presets and the calibration values belong to the phone, not to a project.
* **With the phone on its side** (`ui/Sideways.kt`): what is above and below the plate upright stands in one panel at the
  right, and the 3D view has the rest. A model's tools, a shape in hand, painting and the preview use the same panel, so
  the model stays in sight while it is worked on; the printer's page has two columns. A paint job, a cut being set up
  and an open sheet go on through a turn. Tablets keep the upright layout both ways, and the phone's rotation lock is
  followed.
* **Your presets in one list** (More → Your presets; `ui/OwnPresets.kt`): every printer, filament and process
  preset saved here or brought in, whatever printer it is for, with a search that also finds what was made for a
  printer. Each opens to what it is built on, the printers it names and every setting it holds, and can be chosen
  (when it suits the printer in use), renamed, shared or deleted. One whose base is missing, which no list of Orca
  can show, is there too and says so. Renaming, which the desktop doesn't have, is done on the preset files
  (`renamePreset` in `native/jni/orcacore.cpp`): the presets built on it or made for it follow, and so do the
  projects kept on the phone. A printer is shared without the address, user and password it may hold.
* **Backup** (More → Backup, or the foot of the Projects sheet; `Backup.kt`, `ui/BackupSheet.kt`): every project with
  its models and folder, the user's presets, the fonts they brought in and the last calibration tests in one zip, saved
  or shared. A plate that isn't saved as a project goes in as one. The printer's address and password stay out unless
  asked for. The file is read back before it counts as made. Bringing one in shows first what is in it and how that
  stands to this phone: projects are picked one by one, one that differs comes in beside the phone's own under another
  name, and presets that differ are only replaced when asked. On a phone the app is new on it goes on with the project
  that was open. **It can back up by itself**, every day or every week, into a folder you pick: when the app is left and one is
  due, and only if something has changed since the last. The last five it made are kept, without the printer's address
  and password; other files in the folder are not touched. A backup opens from the backup sheet, the first start's printer list, the model picker or another app.
* **A project as a 3MF file** ("Share" and "Save to phone" in the Projects sheet, for any plate with a model on
  it): the file is what "Save project" gives on the desktop, written by Orca's own 3MF code (`store_bbs_3mf`,
  called from `saveProject` in `native/jni/orcacore.cpp`): the models in their parts, with names, places, paint,
  settings of their own, modifiers and the other shapes, height ranges and layer heights that vary, drawn by
  hand or from the shape; every setting of the printer, the filaments and the process as they would be sliced, with the
  list of what was changed on each preset; filament colours, purge volumes and the tower's place; and the plate's
  picture. How the printer is reached (address, key) is left out. Opened in this app again, such a file is read
  like any project from the desktop: its models, and an offer to take its settings.
* **Several plates** (More → Add a plate; `ui/Plates.kt`, "several plates" in `AppState.kt`): a project can have
  up to 36 plates, as on the desktop. One is worked on at a time. Once there are two, a strip above the bottom
  bar shows them all with how many models each holds: a tap shows another plate, the last pill adds one, and a
  tap on the plate in view opens its menu: settings, rename, duplicate, lock, move before or after its neighbour,
  remove (asked first when it has models). More → Plates shows them all with their pictures; there a plate is
  held and dragged to change the order, which keeps what was sliced. A model is held and dragged onto another
  plate's tab, or onto the last one for a new plate, or moved from its Move tool, and gets a free spot there. A
  plate can have its own build plate type, print order (layer by layer or one by one) and spiral vase in place of
  the project's, and be locked, so that nothing on it is dragged or arranged; its tab shows both. The **order the
  filaments are used in** can be a plate's own too: on the first layer, and on ranges of the layers after it, by dragging
  the filaments in a row (Orca's `first_layer_print_sequence` and `other_layers_print_sequence`). On a Bambu Lab printer
  with two nozzles a plate also has **which nozzle prints which filament**: shared out by Orca, or left or right for each one;
  the preview says which it was. A model its nozzle can't reach is refused, as on the desktop. On a plate
  printed one by one, models are placed and arranged as far apart as the printer's head needs. Each plate is
  sliced, previewed and sent on its own, with the project's printer, filaments and process and its own place for
  the prime tower; the G-code's name says which plate it is, and a result stays valid while another plate is looked
  at and nothing is changed.
  **Every plate in the view** (the button at the start of the strip) shows them side by side in the desktop's grid,
  each with its name on the ground before it. A tap on another plate, or on a model there, goes to it without moving the
  view, and a model held and dragged onto another plate stays where it is let go. Double-tap takes them all in again;
  the preview shows the one plate.
  Only the plate that is worked on has to have its models in memory: the others are kept as the text they are saved as
  and read by the engine again when shown. The view of all plates reads them as well, up to a quarter of the app's
  memory; a model beyond that is drawn as its footprint. A 3MF with several plates comes in plate by plate: the models of its first plate join the plate
  on screen, and every further plate becomes a plate here, with its name, settings and lock, laid out as in the
  file. The 3MF the app writes holds every plate where the desktop expects it (side by side in its grid), with
  its name, settings, lock, picture and its tower's place. Removing a filament or changing the bed size reaches the models on every plate.
* **Slicing**: Orca's engine, in a background thread with progress; the output is the same G-code the desktop
  app writes (start/end macros, object exclusion, time and filament estimates). What Orca's checks refuse, and
  what stops a slice half way (a model with nothing in its first layer), is shown as it is said by Orca, naming
  the model; its warnings can be read in full from the preview.
* **Preview**: extrusions drawn as solid, lit beads coloured by feature or by filament (instanced geometry built
  in the vertex shader, `viewer/SceneRenderer.kt`), a layer slider, what each filament uses and how much of it
  goes into the tower and purging, and a lighter drawing while the view moves on slow GPUs.
* **Sending**: Klipper/Moonraker, OctoPrint, PrusaLink (with its API key, or a user name and password), Duet (standalone
  and SBC) and Bambu Lab. Printers are found by mDNS
  and, for Moonraker, by asking each address of the local network. "Print" asks before it starts the machine and
  reports what the printer answered (started, queued, or only uploaded). The printer is first asked what
  it is doing: one that is printing, paused or not ready is offered the file for later ("Upload only") instead
  of a print it can't take.
* **The plate's picture in the G-code**: the thumbnails a printer profile asks for (its `thumbnails` setting:
  sizes, and PNG, JPG or QOI) are in the file, so the printer's screen and its web page show the print next to
  its name. The desktop takes them from its OpenGL view; there is none where the engine slices on a phone, so
  the engine draws them itself (`draw_picture` in `native/jni/orcacore.cpp`, a small depth-buffered rasteriser):
  the models seen from the front left as in the desktop's picture, lit the same way, in their filament colours,
  part by part and with what was painted. Bambu printers take theirs from the project file, as on the desktop.
* **The printer's page** (`ui/PrinterPage.kt`): the desktop's Device tab
  cut down to what is looked at from a phone. The Wi-Fi icon of the plate, and "Watch" after a print was sent,
  open it: the job with its picture, how far it is, the layer, the time left and when it will be done; nozzle,
  bed and chamber temperatures, set with a tap (up to the limit in the printer's own configuration); pause,
  resume and cancel (asked first); live video from the camera, or a picture every second and a half where there is
  none, switched on by hand; the printer's own words when it is starting, stopped or in error, with a button to
  restart or reconnect it, and a plain message when nothing answers; a link to the printer's own web page. The printer is
  asked every two seconds while the page is on screen.
  * **Why a print waits**: a Klipper printer that pauses a print by itself says why on its console and nowhere
    else (a filament box that could not feed, a sensor that tripped). While a print is paused or stopped, the page
    and the notification show what the printer complained of since that print began, the latest last. Creality's
    coded lines (`{"code":"key836","msg":…,"values":[1,"A"]}`) are put in words, with the box and slot they name
    and the number the printer's screen shows (2836).
  * **Resume is checked first on a Creality printer**: its firmware lifts the nozzle when it pauses, notes by how
    much, and its own resume lowers the nozzle by that much again from wherever it stands. After a pause while the
    print was still starting, the nozzle is back at the bed by then, and the printer answers "Move out of range",
    or drives the nozzle into the bed when the way down is short. The app reckons that move as the printer's macro
    does, and when it would end below the bed it says so and offers to cancel instead of sending Resume. Printers
    whose resume doesn't work this way are not asked.
  * **Controls** (`ui/PrinterControls.kt`) while it prints, folded away until wanted: fan, light, the emergency stop
    (asked first), speed, flow and the nozzle's height in 0.02 mm steps.
  * **Control the printer** (`ui/PrinterBench.kt`, `ui/BedMesh.kt`, `net/Bench.kt`) while it doesn't print, a page with an
    emergency stop that doesn't ask, and that closes when a print begins:
    * **Move**: homing (all axes, or one), the head and the bed in steps of 0.1 to 50 mm and never past the printer's own
      limits, the head sent to a place by a tap on the plate, filament pushed out or pulled back once the nozzle is hot
      enough, the motors let go. A Bambu Lab printer homes all its axes together and has no filament buttons.
    * **Heat**: nozzle and bed for PLA, PETG or ABS with one tap or each by itself, everything off, and on Klipper every
      fan by itself. Creality's fans are pins that only turn from a certain strength on: the percentages are those of its M106.
    * **Z offset** (Klipper; on a Duet only the steps): in steps of 0.01 and 0.05 mm, or found with a sheet of paper. The nozzle
      comes to 2 mm over the middle of the plate, with the mesh in use, and is lowered by hand until the paper drags; that
      height becomes the zero. Saved in the printer's configuration where it has a probe or an end stop to keep it with. A
      printer that finds the bed with its nozzle, as Creality's K1 does, forgets it at a restart: the app then offers to set it again.
    * **Bed** (Klipper): the bed measured at the heat it is printed at, through the printer's own G29 where it has one that
      measures, and shown as a landscape to turn or from above with its numbers; the meshes the printer keeps; saving; bringing
      several Z motors or a gantry level; how far to turn each bed screw (`screws_tilt_adjust`).
    Not in: the mesh and the paper test on OctoPrint, Duet and Bambu Lab, eddy current probes' own calibration.
  * **What each system lets the app do** (`net/Printer.kt`, one class for each: `Moonraker.kt`, `OctoPrint.kt`,
    `PrusaLink.kt`, `Duet.kt`). PrusaLink shows temperatures and controls the job, and lets nobody set a temperature or
    move the head. OctoPrint doesn't say how fast the fan turns, which speed is set or whether the axes are homed: a dash
    stands for what isn't known. A Duet needs RepRapFirmware 3; on its own (without a Raspberry Pi) it doesn't say
    whether the last print was finished or stopped, and the page and the notification say so.
  * **Camera**: MJPEG and single pictures, turned and mirrored as the printer's web page has it, for all four systems (a
    Duet's comes from the settings its web page saves on the board). On Klipper also WebRTC from camera-streamer, go2rtc,
    MediaMTX and Janus, and a page of its own, as they are named in Mainsail and Fluidd (`net/Film.kt`, `ui/FilmView.kt`). Android
    plays WebRTC in its browser engine only, so that part is a web view with a page of the app's in it; it speaks to the
    camera and to no server elsewhere. A camera whose video doesn't come falls back to its single pictures, if it has any.
    Where Klipper, OctoPrint or a PrusaLink on a Raspberry Pi list several cameras, the page switches between them and
    remembers the one looked at last (`net/Eye.kt`).
  * **PrusaLink with a user name and password** (`net/Digest.kt`): HTTP Digest, so the password itself is never sent.
  * **Bambu Lab, on the local network** (`net/Bambu.kt`, `BambuLine.kt`, `BambuFiles.kt`): no account and no cloud. The
    printer has to be in LAN Only Mode with Developer Mode on (without the second, newer firmware takes orders only from
    Bambu's own apps; the app says so). It needs the address and the access code from the printer's screen. A plate goes
    over as a package (`.gcode.3mf`) with its pictures, filaments and checksum, and before a print each filament of the
    plate is matched to a spool in the AMS by material and colour, to be changed by hand; a spool of another material, or a
    plate sliced for another model, is pointed out. Between prints a spool in the AMS is loaded into the nozzle or unloaded with a tap. On a printer with two
    nozzles the page says which nozzle each AMS feeds and what each of them holds, a spool is loaded into the one it reaches
    (or the one picked, where a filament switch lets it reach both), and a filament of the plate is matched only to spools
    that get to the nozzle it prints with. Bed levelling, flow calibration and a timelapse are asked for there. The
    page has the four speeds, the light, the fan and the camera of the A1 and P1 series; the X1, P2S and H2 send video the app
    can't show. These printers sign their own certificates, so the first one met is remembered, and an address that
    answers with another gets neither the access code nor a file until Test is pressed again. The access code never leaves
    the phone unencrypted; the sliced file does when a printer can't secure that connection.
  * **Macros** (Klipper and Duet): those in the printer's configuration, run after a second tap. On Klipper the values a
    macro takes are read from its own text (`net/Klipper.kt`) and can be filled in, each with the default it goes by when
    left empty. On a Duet they are read from the macro's file when it is picked ("param.S", and the default in
    "exists(param.S) ? param.S : 215"). Klipper's helpers (a name starting with `_`) and its replacements for standard commands are left out.
  * **Console** (Klipper, OctoPrint and Duet, `ui/PrinterConsole.kt`): what was sent to the printer and what it said, and a line to
    type G-code in, with Klipper's own commands offered while typing. During a print, and for `M112`, it asks before it
    sends. Temperature reports that weren't asked for are left out. A Duet keeps no record, so there it starts empty.
    OctoPrint tells its terminal only to its own page's socket, which the app listens to (`net/OctoTalk.kt`), leaving out
    the lines of the print and OctoPrint's own questions; the key's user needs the right to see the terminal.
  * **Spoolman** (Klipper with Moonraker's `[spoolman]`, `ui/PrinterShelf.kt`): the spool in use and what is left of it,
    choosing another or none, and putting it on the plate as the first filament on a printer without a filament box.
    There the Print dialog also says when the plate takes more than is left or was sliced for another material (for a
    plate that prints with one filament). Spools are added and edited on Spoolman's own page.
  * **Print history** (Klipper): the last 50 prints, how each ended, how long it took and the filament it used.
  * **Files on the printer**: the G-code it holds, newest first, to start again or delete.
  * **Followed in the notifications** (`PrintLive.kt`, `PrintWatch.kt`): how far the print is, how long it still takes,
    when it should be done, the layer and the plate's picture, also with the app closed; a tap opens the printer's page. On
    Android 16 it asks to be a Live Update (lock screen, chip in the status bar); whether it is shown as one is up to the phone. The
    printer is asked every ten seconds while the screen is on and hardly at all while it is off. "Hide" takes it
    away for that print. A notification says when the print ends, pauses or fails: for that the phone looks every ten minutes
    at most while it sleeps, so it can come up to about ten minutes late. All of it only on the printer's own network.
* **The printer's filaments**: a Creality CFS, a Happy Hare MMU or filament lanes (AFC and others that keep
  `lane_data`) are read the way the desktop reads them, with the material and colour of each place. "Use them
  on the plate" (on the printer's page, and "From the printer" in the filament sheet) makes each place the
  plate's filament of the same number: a slot that already holds the spool's material keeps its preset, else it
  gets the preset the plate already prints that material with, else the one last chosen for it by hand, else
  Orca's generic one for this printer, and every slot takes its spool's colour. What would change is shown
  first. Before a print starts, the Print dialog says which of the filaments the plate uses the printer does not
  hold (another material, an empty place, no such place). A place of a CFS that the box itself reports as
  unknown shows as "not known" and is left out of "Use them on the plate"; the Print dialog says so of a
  filament that prints from it.
* **Changing printer keeps the materials**: a filament whose preset the new printer does not have becomes one
  of the same material there (the desktop does the same), rather than the printer's default.
* **Long jobs go on out of sight** (`Work.kt`): a slice or an upload continues with the screen off or another
  app in front (a foreground service and a wake lock around the job, which stays where it was), shows how far
  it is in the notifications, with Stop for a slice, and says how it ended when the app was not on screen:
  sliced, with time and weight; on the printer, with what the printer answered; or why not. An upload is
  finished even when the app is swiped away, so the printer is not left with half a file; a slice has no screen
  left for its result then and is stopped. The screen stays on while a job is watched. Android is asked once,
  at the first slice, whether notifications may be shown; without them everything works the same, unseen.
* **A job that was cut short is explained**: Android ends an app that needs more memory than the phone has,
  without a word. A job under way is noted on disk, and the next start says what was lost and, where Android
  recorded it (version 11 on), why: out of memory, a fault in the app, or closed. Half-written G-code is cleared.
  Upload failures are said in words to act on (the printer can't be reached; the connection was cut on the way;
  the printer stopped answering) rather than the network's own.
* **Calibration** (More → Calibration; `Calib.kt`, `ui/Calibration.kt`, "calibration tests" in `orcacore.cpp`):
  Orca's test prints for one filament, built by the engine from the desktop's own models with the changes the
  desktop makes to the settings for each: temperature tower, flow rate (the quick one-print test, its fine
  version, and the two passes), pressure advance (tower, lines, pattern), retraction, max volumetric speed and
  vertical fine artifacts. The desktop builds these in its window code, which is not part of the Android
  engine, so that part is rewritten in the JNI layer. Each page starts from Orca's values for the material and
  the extruder, and says how big the print will be before it is sliced; a test taller than the printer can't be
  sliced, and one too wide for the plate is refused with its size. The filament under test is picked among the
  plate's (the desktop always tests the first one), and only that filament's settings are changed. A test does
  not touch the plate: it is sliced on its own, shown in the preview (zoomed on it) and sent like any other
  job, and a test that fails leaves the last result where it was. "Reading the print" on each page turns what
  the print shows (the block, the tile, a height measured from the plate, or the number beside the best line)
  into the setting's value, and one tap puts it on that filament as an edit, to be saved as a preset like any
  other edit.
  The pressure advance pattern also comes in a batch: one pattern for each pair of several speeds and accelerations,
  starting from those the process prints with. Each has its flow and acceleration printed on it. The
  values read off them become Orca's adaptive pressure advance table on the filament; patterns that can't be read may
  stay empty. A batch the plate has no room for is spread over several, whole accelerations to a plate where they fit:
  each plate is sliced as a print of its own from the page of the test, and what is read off all of them goes into one
  table. Readings are kept while the app is closed.
  Three more tests are about the printer: cornering (jerk, or junction deviation on a Marlin 2 that uses it) and
  the two of input shaping, frequency and damping, for Klipper, RepRapFirmware and Marlin 2; other firmwares are
  told why not. Each prints one of Orca's towers as a spiral at the profile's top speed and acceleration, with the
  value rising from the plate to the top, and the page says so before it is printed. They are read with a ruler:
  the height on the X side and on the Y side (one height for corners, and on RepRapFirmware, which shapes both
  axes alike) becomes the value printed there. The result goes on the printer: as its limits for corners (and as
  the process's jerk where the process sets none and the firmware is not sent the limits), as its input shaping
  settings on Marlin 2 and RepRapFirmware, and on Klipper, which Orca does not send those settings to, as a
  `SET_INPUT_SHAPER` line at the end of the start G-code that the next result replaces. What the frequency test
  found is filled in on the damping page.
  On a **belt printer** the tests lean by the belt's angle, as the desktop does it, so that what is read by height still is:
  the towers stand on a wedge of support, and the temperature test is a row of blocks along the belt, one for each
  temperature. Pressure advance is found with the tower there: Orca doesn't draw its lines and patterns on belts yet.
* **Belt printers**: the preview turns the machine's slanted coordinates back, so a print is seen standing on the belt where
  its models are (`BeltFrame` in `model/Gcode.kt`), and a belt without an end takes models longer than the plate drawn.

## Building

* `app/` – Kotlin + Compose app: plates (3D view, model tools, filament slots), projects, preset pickers and
  settings editors, G-code preview with a layer slider, network upload/print
  (Klipper/Moonraker, OctoPrint, PrusaLink, Duet, Bambu Lab), and a page for what the printer is doing.
* `native/` – how `liborcacore.so` is built:
  * `docker/Dockerfile` – build container (Debian trixie + cmake/ninja/autotools), used with NDK r27d.
  * `toolchains/<abi>.cmake` – NDK toolchain wrappers (API 28, c++_static).
  * `scripts/deps.sh <abi> <deps…>` – Orca's own `deps/` superbuild, cross-compiled.
  * `scripts/openssl.sh <abi>` – OpenSSL 3.0 (libslic3r only uses MD5 from it).
  * `patch_orca.py <OrcaSlicer checkout>` – CMake patches so the tree configures for Android
    (skips OpenGL/GLFW/curl/Python and everything past libslic3r), and the one change to the engine's own
    code: the G-code processor's list of moves gets its room up front (see "Memory" below).
  * `scripts/build_core.sh <abi>` – builds libslic3r + `jni/orcacore.cpp` into `dist/<abi>/liborcacore.so`.
* `app/src/main/assets/resources.zip` – Orca's `resources/profiles` (JSON only) and the models of its
  calibration tests (`resources/calib`), unpacked on first run.

Layout expected by the scripts (mounted at `/w` in the container): `src/OrcaSlicer`, `android-ndk-r27d`,
`tc/`, `scripts/`, `jni/`, `dl/`, `build/`, `out/`, `dist/`.

Copy `dist/<abi>/liborcacore.so` to `app/src/main/jniLibs/<abi>/` and run `./gradlew assembleDebug`.

## Memory

Slicing works on a real phone: a Samsung Galaxy Z Fold 6 (12 GB of memory) has sliced one job after another
without trouble. What a phone can still run short of is room for a very large job, and the figures here say
how much that takes. They were measured on the test VM (x86_64, 4 GB), which has far less memory than such a
phone: the app at rest holds about 250 MB of native memory, most of it the profiles of the chosen brand and Orca's
filament library, each preset a full set of options as on the desktop. A slice adds the print itself and, while
the G-code is written, about 100 bytes for every move in it: the engine keeps a record per move for the
desktop's preview. Two 125 mm vases at 0.12 mm layers with fuzzy skin (2.2 million moves, 51 MB of G-code,
a twelve-hour print) peak at 1.14 GB, in the last pass that writes the time marks into the file; four of them
needed more than that VM could give, and Android ended the app.

Two things are done about it. The list of moves gets its room set aside when it is made (address space only, a
quarter of the phone's memory; `patch_orca.py`), so it is never copied into a bigger block: that copy holds a
print's moves twice for a moment (180 MB more, on the job above, at four fifths of the way), and on a job
whose list happens to fill up near the end it is the highest point of the whole slice. And what a slice used is
handed back to the phone as soon as it ends (80 MB sooner on that job), before the preview asks for its own.
The G-code is the same byte for byte with and without the change. The preview keeps 32 bytes per drawn segment,
two million at most.

Not done: dropping the per-move records altogether (parts of the engine read them back, one of them to write
pre-heat commands for printers with several nozzles), and loading only the presets of the chosen printer.

## Not there yet

* The top piece of a cut at an angle stands another way than before, and layers are always level: it loses the layer
  heights that were drawn or set for a height range (said after the cut).
* The assembly view shows and moves whole models: the parts of one model can be spread apart there, but are moved on the plate.
  Text and drawings raised on a model can't be measured, nor can a model of more than 1.5 million triangles.
* Moving a part: modifiers, cut-outs and support shapes stay where they are. It can be undone until something else is changed
  on the model, or the app is closed.
* Text and drawings: text inside an SVG has to be turned into paths first. A gradient prints in the one colour in its middle. In a 3MF they travel as shapes, each colour as one of
  its own: the words can't be changed after opening it.
* From 3MF projects: layer heights edited by hand come with a model that is opened as one model; where several models
  are read as one they are named, not used. A project's own presets are
  not saved as presets here, so a filament in a material nothing on the phone covers stays as it is (and is
  said). Projects "published" without their settings file bring their models only.
* Projects: the app does not sync, and an automatic backup is made when the app is left, not while it is closed.
  A project's 3MF file holds no sliced result (the
  desktop slices it again). Read back into this app, a model's adaptive-layer recipe comes as
  a drawing by hand: the same layers, without the quality slider that made them.
* Several plates: a project from a file opens by itself, or its plates are added after the ones there. A model moved to a
  plate with no room left stands in its middle until that plate is shown, also in an export.
* Presets: the bed model and texture that come in a printer bundle, and the desktop's account sync. A preset can be
  read setting by setting for any printer, but changed only with a printer it suits chosen.
* Long jobs: a slice does not outlive the app being swiped away, and one that Android ends for memory is lost
  (said at the next start, not resumed).
* Belt printers: pressure advance lines and patterns, and the overhang models of the desktop's belt tests.
* Calibration: the values a filament test's page opens with are the last ones sliced, also after a change of printer ("Back to Orca's
  values" brings that printer's).
* The notification when a print ends: the printer is asked every ten minutes at most, oftener near the end, and only
  on its own network. Android may add some minutes while the phone sleeps.
* Bambu Lab: the video of the X1, P2S and H2 series, and printing through Bambu's cloud.
* Creality Print on stock firmware, and ElegooLink.

## Checked on

A real phone, a Samsung Galaxy Z Fold 6: its owner has sliced there several times in a row and printed what was
sliced on a Creality K1 Max, sent from the app. The
feature-by-feature checks that follow were made on an x86_64 Android 13 VM (native build), with simulated print
hosts and the real Moonraker server software, in light and dark and at 411 dp and 360 dp wide. Painting was
checked there against the G-code it gives: painted
colours as tool changes, supports only under a painted overhang (and none under a blocked one), wall loops
starting on a painted seam, fuzzy walls on the painted face alone. Presets were checked with files laid out as
the desktop writes them (`mkpresets.py` in the test kit: a single preset, printer bundles of two brands and one
made from scratch, a filament bundle, zips spanning brands, and files that are no presets), down to the values
in the G-code of a slice made with them; no file exported by a real desktop install has been tried yet.
Project settings were checked the same way (`mkprojects.py`: a project for the same printer with changes on
every preset, one with a desktop user's own presets, a two-colour Bambu project on a Creality printer, another
nozzle size, a material nothing covers), and with projects a real desktop wrote: the pressure-advance
calibration projects in Orca's sources (Bambu H2D with eight filaments, A1 mini), opened on a Creality and on a
Bambu printer and sliced. No project saved by the user's own desktop install has been tried yet.
What a model has of its own was checked against the G-code of a project made for it (`K1 own settings.3mf`,
read with `tools/owncheck.py`): the brim and the supports only the model asks for, five wall loops and seven top
layers in one part alone, a corner filled solid in the second filament by a modifier (and nothing of that
filament elsewhere), nothing printed in the slot a negative part cuts, no supports under the half of an overhang
a blocker covers, 0.1 mm layers between the heights of a range; then each switched off or taken away in the app
and sliced again, a range made in the app, a restart in between, and a plate saved by the version before. The
H2D calibration project, whose eight models each carry a modifier with per-nozzle speeds, slices with them.
Shapes made in the app were checked the same way on a plain block (`K1 arm plain.3mf`, `tools/shapecase.py`): a
box modifier made, sized and given its settings by hand in the app prints solid in the second filament exactly
where it is and nowhere else; a cylinder cut-out leaves a hole of its diameter and a sphere a pocket of its
depth; supports stop at a blocker and exist only at an enforcer (the same G-code whether the enforcer was typed
in the app or written into the saved plate); a modifier follows a model turned a quarter and enlarged by half,
and a shape made on that model comes out square to the plate; shapes made here and volumes from the file work
side by side, each switched on its own; a shape stays in place when a file is added to its model as a part.
The forms and seam shapes of 0.25.0: a block with one cut-out of each form measured in the G-code at five heights;
a cube for each kind of seam shape, with the seam read back layer by layer (middle, 3 mm left, 3 mm right, inside,
elsewhere); a T from an STL file as a cut-out, resized; the same models saved to a 3MF, opened again and sliced
beside the originals (seams the same, hole edges within 0.02 mm); a cut through the block, each piece keeping the
shapes that reach into it. Dragging was tried on a model that is turned, mirrored and stretched, and with text from
the front of a cube to its side and its top.
The shapes that come with a 3MF, which 0.26.0 makes the plate's own: six models with cut-outs, modifiers, a support
blocker and a seam shape of their files, some of them turned, mirrored, stretched and askew, sliced by 0.25.0 and
by 0.26.0 from the same saved plate. Every line type comes out as long as before (a gap fill of 1.5 mm of filament
differs by 0.02), and no wall is more than 0.02 mm from where it was. Then saved to a 3MF with their turns, opened
again, cut in two, and added to a model as a part.
The printer's page was checked against a simulator that answers with what a real K1 Max with a CFS says
(`fake_moonraker.py` in the test kit replays answers read from one, and pretends to print what it is sent):
ready, printing, paused, finished, cancelled, stopped by an error, Klipper starting, shut down, in error and not
running, and no answer at all; pause, resume and cancel arriving as the calls Moonraker documents; a CFS with an
empty place and a spool only its `same_material` list explains, a Happy Hare unit, filament lanes, and a printer
with no box and no camera; taking the spools onto a plate of one, two and four filaments, and the warning before
a print whose filaments the printer does not hold. The pictures in the G-code were read back by the real
Moonraker software: PNG at 96 and 300 px for a Creality profile, QOI and PNG at five sizes for a Prusa one, for
a plain model, one in parts and a painted one. No real printer's page has been looked at from the app: where a
K1's camera answers (ports 4408, 4409 or 8080) is taken from its firmware's layout, not tried.
What the page can change was checked against the same simulator, extended to carry the commands out: temperatures set
and turned off, fan, speed, flow, nozzle height, light, homing, moving the head, letting go of the motors, starting and
deleting a file it holds, the emergency stop and the restart after it, live video, and the notifications that a print
ended or was paused arriving with the app closed. None of these commands was sent to a real printer.
OctoPrint's page was checked against the real server (OctoPrint 2.0.3) with its own virtual printer, each command looked
up in its serial log. PrusaLink and Duet (on its own and with a Raspberry Pi) were checked against simulators written from
their published specifications, not against real ones. For each, a print was started from the app, and the notification that it
ended came with the app closed.
STEP files were checked with four from Orca's own sources (a bracket, an assembly of three solids, a cone, a surface
model) and a broken one, one of them sliced to G-code; none of them is a large assembly. Connectors were checked by cutting
eight models (blocks turned, stretched and mirrored, a twisted vase, a tube, two parts in one model, blocks with a hidden cavity, a
ball of 357,000 triangles) across X, Y and Z: every piece closed, the volumes of pegs and holes within 2 % of what
was asked for, and places too near a side, a cavity or each other refused. No connector has been printed, so the gap
that fits best is not known yet: 0.15 mm on every side is a guess to start from.
Text that follows the surface was checked on the VM (0.36.0) on a tapered cup, a ball and round the corners of a box: its mesh
is closed, and its two sides lie 0.4 mm inside and 1 mm outside the surface to within 0.03 mm. On the cup and the ball the outer
wall in the sliced G-code moves by the 1 mm asked for, out for raised text and in for engraved.
A drawing of five colours round the cup (0.42.0): each colour's mesh is closed, their volumes add up to the whole, also after a cut through it,
and in the G-code each has its outer wall 1 mm out in a filament of its own. Not printed yet.
Measuring was checked on the VM (0.40.0) on a plate with two holes, a wedge and a painted model of two parts, whose sizes are
known: lengths, diameters, areas, distances and angles came out to the hundredth, also with a model stretched, turned
or moved in the assembly view, and after undoing that. Not against the desktop's own readout.

Moving a part was checked on the VM (0.41.0) with a painted post on a base, the model as it came and turned and enlarged: dragged,
lifted, turned, resized, taken out. In the G-code the post is where it was put, in its colours, and the base where it was; text on
the post went along, a copy of the model stayed as it was. A part of 300,000 triangles takes some seconds to pick up and to put down.
Undoing it was checked there too (0.42.0): two steps in a row with the model turned on the plate in between, a part taken out, and a part with a
bent drawing on it, after which the plate was saved exactly as before.

Cutting through raised text was checked on the VM (0.37.0) with flat text on a box, straight across and at 28° on the box turned, stretched
and mirrored, and with text that follows a tapered cup: every half closed, their volumes adding up to the whole, and the raised wall in
the G-code of the cup's two pieces going on from one to the other. The assembly view was checked there too: moving, dragging, turning and joining models of three plates, undo,
a restart, and a 3MF file written and read back with every model where it was, turned, stretched and mirrored ones included. Such a file has not been opened on the desktop yet.
Text and drawings were checked with several fonts, accented letters, letters a font lacks, and filled, outlined and broken SVG
files: every mesh closed and of the size asked for; in the G-code of a block, the raised letters print in their own
filament on their own layers only and the engraved ones are left out of its top. None has been printed yet.
Taking apart was checked with a box, its lid and two pins
in one file, turned by 45°. Slicing all plates: three plates, one of them refused, one cancelled midway, and a change
to one plate leaving the others sliced.
Long jobs were checked on the VM with the app sent to the background: the service, its wake lock and the
progress notification while a slice runs, Stop from the notification, the notice that a slice ended (and none
after a stop, and none while the app is on screen), an upload slowed down by the simulator finishing after the
app was left and after its task was removed, a print started that way, the upload cut by stopping the
simulator, a printer that is off, notifications refused, and the screen kept on only while a job runs. The
message after a job was cut short was checked by killing the app during a slice and during an upload, and for
memory with the record Android itself wrote when it ended the app on the four-vase plate. All of it on
Android 13: the rules for such services are stricter from Android 14 on and were followed from the
documentation, not tried.
Calibration was checked against the G-code of every test for the K1 Max profile (`tools/calib.sh` and
`tools/gflow.py` in the test kit): the nozzle 5 °C colder every 10 mm, on the tested filament alone; each flow
tile's top printed with the amount its label says, in all four prints; a pressure advance value for every
millimetre of the tower (as `M900` on a Marlin profile with a Bowden extruder), on the lines and on the
pattern; the retraction a step longer every millimetre; the max-flow wall faster with height up to the volume
asked for; the VFA tower's speed band by band up to what the filament allows, with a warning past that; and
tests for the second and the fourth filament printed by that filament at its own temperatures. What a reading
gives (a block, a tile, a height, a number) was compared with the G-code at that place and seen again in the
next slice of the plate. A pattern too wide for the plate and a tower too tall were refused, the first leaving
the earlier result in place, and a test's G-code was sent to the simulator. None of the tests has been
printed: what to look for on each is taken from the desktop's guides.
Input shaping and cornering were checked the same way for Klipper (K1 Max), Marlin 2 with junction deviation
(Ender-3 V3 SE) and that profile set to RepRapFirmware: the value on every layer from the first to the last, one range for
each axis, the damping and the shaper on the second layer, the profile's top speed and acceleration. A height read
off each came to the value the G-code has there, and the next slice of the plate carried it: the start G-code line on
Klipper, `M593`, the junction deviation and the jerk elsewhere. Which side shows which axis was read off the letters on the
towers. Older Marlin and Bambu Lab printers are told why the shaping tests aren't for them, and values kept from
before a change of firmware are dropped rather than sent. Not tried on a printer.
A pressure advance batch was checked pattern by pattern in the G-code on square plates (300, 256 with a blocked corner,
and 220 mm) and a round one: where each stands, its speed, its acceleration, its flow and all its values. Values typed in for
three of six patterns became a table, and the next slice of the plate changed its pressure advance along with the speed.
A single result afterwards switches the table off. A batch of 20 patterns became plates of 12 and 8, and one of 26 two plates
of 13, each with the right speeds and accelerations in its G-code; a value typed in for the first plate was still there after
the app was closed and the second plate sliced.
Controlling the printer by hand (0.46.0) was checked with the real Klipper and Moonraker on two virtual printers (a probe, an end
stop), and with a stand-in that has the macros, fans, limits and bed mesh of a real K1 Max (read from it, nothing sent to it):
homing, moves refused past the limits or before homing, going to a place, filament refused by a cold nozzle, fans, the paper
test with and without a mesh, the offset saved over a restart, the bed measured and the mesh saved, the screws, the emergency stop, a
print that begins while the page is open. In light and dark, with large text, upright, sideways and at the size of an unfolded
phone. None of it was tried on a real printer; levelling several Z motors or a gantry was not run at all.
Why a paused print waits, and the check before Resume (0.45.1), were checked against the same simulator replaying the console,
the resume macro and the filament box of a real K1 Max with a CFS whose box could not feed at the start of a print (read from
the printer, nothing sent to it): each of its three failed tries shows the box's error in words on the page and in the
notification; Resume explains and sends nothing when the nozzle stands 2 mm above the bed and the printer would lower it by 37,
and when the way down would end 7 mm inside the bed; it goes through after an ordinary pause and on a printer without that
macro. A place the box reports as unknown shows as "not known" on the page, in "Use them on the plate" and in the Print dialog.
None of it was tried on the real printer.
Following a print in the notifications (0.45.0) was checked on the VM (Android 13) with a simulated Klipper printer: sent with the
phone put away and the screen off before the upload was through, paused and resumed, the printer off and back, the app swiped
away and updated meanwhile, hidden, switched off, and a tap with another printer connected by then. That Android 16 takes the
notification for a Live Update was checked with that version's own classes (Robolectric), not on a phone.

Belt printers (0.44.0) were checked in the G-code with the profiles of an IdeaFormer IR3 V2 and a Printcepts BabyBelt Pro: turned
back to the belt, two cubes and every test stand where the preview shows them, past the line the printer purges at the start
of the belt. The temperature blocks have a temperature each, the flow tiles their flow, and pressure advance, cornering,
input shaping, max flow and VFA begin at the base of the leaning model, not in the wedge under it, and rise evenly to its
end; the tests printed as a spiral climb evenly in the tilted layers. On a K1 Max the tests give the same G-code as before.
**No belt printer has been tried.**
Which AMS feeds which nozzle, loading, unloading and swapping on each, a filament switch, and spools offered only to the
nozzle they reach were checked with a stand-in for a printer with two nozzles that answers as Orca's sources read it. The
prime tower on such a printer now starts in the area both nozzles reach; before, the default place was refused on an H2D.

Backups were checked on the VM by emptying the app and bringing one in: projects, model files, the font and the presets'
settings were the same as before, compared outside the app. The same backup opened again offers nothing. Backups made
awkward on purpose were opened too: cut short, from a newer version, not a backup, with a damaged model, a project or
preset that can't be read, paths of another phone, names that are taken, a model file whose name belongs to another file.

Projects were checked on the VM: a plate saved as a project and changed afterwards (the file follows, the
picture is redrawn when the list opens or the app is left), the app stopped and started with a project open,
projects renamed (a name twice is refused), duplicated and deleted, open or not, a plate that is no project asked
about before another takes its place, going back and forth between projects with different edits and between a
Creality and a Bambu printer, a project whose printer preset does not exist (it opens with the printer in use and
says so), and model files kept while a project uses them and gone afterwards. The 3MF file was checked three
ways. Read back by this app: a plate with a painted model and one with settings of its own, a modifier, a
cut-out, a height range and adaptive layers, edits on the process, on two of four filaments and on the printer
came back with all of it (the adaptive layers as heights drawn by hand, since 0.17.0), the settings as an offer
listing exactly those edits.
Opened by the desktop: the official OrcaSlicer 2.5.4 for Linux, run in a container, opened such a file in its
window with the printer, the four filaments in their colours, the process, both models and the tower in place.
And sliced by the desktop from the command line, next to the phone's own slice of the same plate: every setting
written into the two G-code files is the same (only the desktop's bookkeeping lists differ), as are the weight of
each filament, the number of filament changes and the layers, with the print time a second or two apart, for a
two-model plate and for the plate with own settings, shapes and edits; the plate that mixes adaptive layers with
a prime tower is refused by both in the same words. The moves themselves are not the same line for line (where
some paths start differs between the two builds). Not tried: a desktop older than the engine here (the file says
2.5.4), Bambu Studio, and the desktop of the phone's owner.
Cameras were checked on the VM (0.21.0): the real go2rtc 1.11 and MediaMTX, a stand-in for camera-streamer written after its
source, both kinds of Duet, every way of turning the picture, a camera that dies and comes back, and one that never
plays. The VM can't decode H.264, which most such cameras send: that was seen to play with the same page in Chromium on
a computer, not yet on a phone.
OctoPrint's console was checked on the VM (0.34.0) with the real OctoPrint 2.0.3 and 1.11.8 and their virtual printer, idle and in
the middle of a print, and with a user who may not see the terminal. Janus video was checked with the real Janus 1.4.1, over its web
address and its socket, for longer than it keeps a silent session, and with the server restarted in between. The picture was VP8.
Several cameras, PrusaLink's sign-in and the values of a Duet's macros were checked on the VM (0.33.0) with stand-ins: a
Klipper printer, OctoPrint and a PrusaLink with two cameras each or more, one turned, one switched off and one dead; two
PrusaLinks that check every signature, one asking as the printer's own board does and one with SHA-256 and a counter,
with right and wrong passwords, uploads, and what they ask to be signed running out in between; both kinds of Duet. None of
it has been tried on a real printer yet.
The layout for a phone on its side was checked on the VM (0.29.0) by turning its screen, at 731 × 411 and 640 × 360 dp:
the plate, a cut, a shape dragged with a finger, a band painted and typed, a model dropped on another plate's tab, a slice
and its preview, a search with the keyboard open, and the printer's page. A camera hole at the edge was not there to try.

The list of presets and renaming were checked on the VM (0.28.0) with presets for two brands, one printer made from
scratch with its own filament and process, a filament built on another of the user's and one whose base is missing: every
file was compared before and after, a saved project and the one open followed with their unsaved changes, and the G-code
sliced afterwards names the renamed presets. Names that are taken, Orca's own or can't be a file are refused. Projects
were sorted, searched and moved between folders with fourteen of them. Folders in folders (0.43.0) were moved, renamed, joined and emptied there,
six levels deep, and folders from before with a slash in their name stayed one folder.

The console, the values of macros and Spoolman were checked on the VM (0.20.0) with stand-ins for a Klipper printer and for
both kinds of Duet, and Spoolman also with the real Moonraker and Spoolman 0.27.1, without a printer behind them. None of
it has been tried on a real printer yet.
Cuts at an angle were checked on the VM (0.18.0): twelve through the app's own engine, in all three directions, on
turned, stretched and mirrored models, with pegs and dowels: both pieces closed, each on its own side of the plane to
0.002 mm, adding up to the whole, connectors of the right volume square to the face. One made in the app was sliced,
the top piece printing its first layer over the whole cut face. None was printed.
Bambu Lab printing was written from what others have published about these printers (OpenBambuAPI, the Home Assistant
integration, OrcaSlicer's own code) and checked on the VM (0.23.0) against a stand-in for a P1S made of a real MQTT server, a
real FTP server that insists on one TLS session as the printers do, and a script that answers like the printer: finding it,
a wrong access code, Developer Mode off, a changed certificate, a three-colour plate, another spool than the
one proposed, the spool holder, starting a file again, every control, the camera, orders refused or not answered, and the notification at the end.
Loading, changing and unloading filament (0.43.0) likewise: the orders are those of OrcaSlicer's Device tab, and none is offered during a print.
**No real Bambu Lab printer has been tried**: if you have one, please say how it went.
What the pieces of a cut keep was checked on the VM (0.24.0): cuts and splits of painted models through the app's own engine
(turned, stretched, mirrored, with pegs and dovetails, of several parts, a ball of 357,000 triangles), the paint on the pieces compared
with the whole: at most 0.27 % of the area differs and no new face is painted. In the app a block with two painted colours, drawn
layer heights, a height range, a cut-out and a modifier was cut level, turned over, sideways and leaning; the level pieces and the
turned-over ones were sliced: colours, walls and every layer height sit where they were on the whole block. None was printed.
The painting tools were checked on the VM (0.22.0): 23 checks through the app's own engine against areas and heights worked
out by hand (bands on turned, stretched, mirrored, scaled and many-part models and on a ball of 357,000 triangles, gaps, the
flat brush, painting in a cavity), and a band painted in the app from 5 to 24 mm was sliced: the walls change filament at
exactly those layers. None was printed.
Several dovetails in one cut, and tapered ones, were checked like the plain ones below (0.22.0): ten more cuts, and three
that have to be refused. None was printed.
Snaps and dovetails were checked the same way (0.19.0): five cuts with snaps and eleven with a dovetail, level and at an
angle, up to a ball of 357,000 triangles: every piece closed, the volumes as worked out by hand, the two halves of a dovetail
apart by the gap and nothing else, and those without room for their walls refused. None was printed, so how firmly a
snap holds is not known.
Layer heights drawn by hand were checked on the VM (0.17.0): eight blocks with drawings of every kind (a slope, a
step, one stretched to twice its height, one beyond the printer's limits, a broken one, a block on its side) sliced
on one plate, and every layer in the G-code compared with its drawing: at most 0.0001 mm apart. The same for one
drawn with a finger, and for one that came in a 3MF in the desktop's format. A project saved as a 3MF and opened again brought every
drawing back, and a dome with adaptive layers sliced to the same layers from that file. Nothing was printed with
it yet.
What a plate has of its own was checked against the desktop (0.27.0): a project of three plates, one plain, one a spiral
vase on another build plate, one locked and printed one by one, written by the app as a 3MF and sliced by the desktop's
command line. The desktop used each plate's settings, and its G-code has the same weight, the same layers and the same
length of filament for every line type as the app's. Opened in the app again, the file brought settings, names and lock
back. Also on the VM: plates dragged into another order with their G-code kept and renamed, in a list longer than the
screen too; a model dragged onto another plate's tab, onto the one that adds a plate and back onto its own; a locked
plate that lets nothing be dragged or arranged; and a plate printed one by one that Orca refused as too tight and took
once arranged. Not tried: a second finger put down in the middle of such a drag. None was printed.
Drawings in their colours (0.39.0) were checked on the VM with an SVG of overlapping shapes, a gradient, an outline and a background
left out: opened as a model and raised on a block, the G-code lays down the area worked out by hand for each colour, in the
right filament (within 5 %), and the same in all after the block was cut through the drawing. The filaments follow when one is
removed, on the plate on screen and on another; the colours are parts of their own in the 3MF. A drawing of 24 colours came
down to 16, and one whose colours hardly differ stayed one piece. Automatic backups were checked there with the clock of the last one
set back: made when the app was left, none when nothing had changed, the sixth clearing away the first and leaving a file
of someone else's alone, and a folder that is gone said on the sheet. A folder in a cloud app has not been tried. None of the drawings was printed.
The nozzles of a printer with two (0.38.0) were checked on the VM with the profile of a Bambu Lab H2D and three cubes in three
filaments: shared out by Orca and chosen by hand, the G-code names the nozzles the app shows and heats the right one first; the choice
comes back from the 3MF the app writes and follows when a filament is removed; a cube on the strip the left nozzle can't
reach is refused with that nozzle and printed with the other. **No printer with two nozzles has been tried.** The height range of a block
cut at 30° was sliced: its five walls are where they were on the whole block, leaning with the piece.
The view of all plates and the filament order (0.35.0) were checked on the VM: going to a plate by its ground and by a
model on it, models dragged from the plate in work and from another one, the picture staying still meanwhile, back from
the preview and from painting, upright and sideways, dark and light; and five plates of 400,000 triangles each, of which
two beside the one in work were read and two shown as footprints. Four cubes in four filaments sliced with an order for the
first layer, one for layers 2 to 50 and one from 51 up print in exactly those orders on all 100 layers; the orders come
back from the 3MF the app writes, and follow when a filament is removed. That 3MF wasn't opened on a desktop.
Several plates were checked on the VM: plates added, renamed, duplicated and removed, a model moved to another
plate and to a new one, one that had no spot given placed when its plate was
shown, the app stopped and started in between, a filament removed while a model on another plate named it (in
its own filament, a setting and a height range: renumbered like those on screen), the bed made narrower and
wider again (the other plates' models move with it), plates saved as a project, left for a one-plate project
and opened again, each plate sliced on its own with its result still there after a look at another plate, in
dark and light and at 360 dp. A project of two plates written by the app was opened by the desktop's window
(each plate with its models, the tower on the first) and sliced by its command line, plate by plate: 41.86 g in
100 layers and 7.50 g in 150 layers, the same as the phone's slices of the two plates. A project of four
plates, one of them empty, gave the same weight and layers on both sides for a plate in the grid's second row
(the desktop's command line slices such a project plate by plate only: "all plates" stops at the empty one,
which is its own rule). The other way round, the two-plate project as the desktop itself writes it came in as
two plates, the second under its name. Not tried: a project with several plates from the user's own desktop.
The arm64 release APK was run on the same VM through its ARM translation before it went out. On the phone
named at the top of this section its owner has sliced and, since version 0.10.0, sent the result to a Creality
K1 Max over the network and printed several objects that way (their report); the first version (0.1.0) was
tried on a real phone as well. From the test setup that printer was only found, identified and asked for its
state, read-only: no file has been sent to a real printer from there.

## License

Orca Mobile is free software under the [GNU Affero General Public License v3.0](LICENSE), the same license as
OrcaSlicer, whose engine and profiles it is built on. Credits, the changes made to OrcaSlicer and the licenses of
every library inside the app are in [NOTICE.md](NOTICE.md); the app shows them under More → About Orca Mobile,
with a link to this source.

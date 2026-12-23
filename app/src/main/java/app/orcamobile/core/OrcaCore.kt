package app.orcamobile.core

/**
 * Bridge to OrcaSlicer's libslic3r (liborcacore.so). All calls are blocking; run them off the main thread.
 * Every function returns JSON text; see orcacore.cpp for the shapes.
 */
object OrcaCore {
    val loaded: Boolean
    val loadError: String?

    init {
        var err: String? = null
        try { System.loadLibrary("orcacore") } catch (t: Throwable) { err = t.message ?: t.toString() }
        loaded = err == null
        loadError = err
    }

    interface Progress { fun onProgress(percent: Int, message: String) }

    /** resourcesDir holds `profiles/`; dataDir is a writable scratch/user dir. */
    external fun init(resourcesDir: String, dataDir: String): String
    /** The names of the brands Orca ships profiles for. */
    external fun vendors(): String
    /**
     * [{model, name, family, nozzles:[..], presets:[..]}] for one brand, for the printer picker. The brand is loaded
     * beside the one in use, not in its place; an empty name tells the engine the picker was closed and lets it go.
     */
    external fun printerModels(vendor: String): String
    /** Loads the vendor if needed and selects the printer preset. Returns bed + compatible presets. */
    external fun selectPrinter(vendor: String, printerPreset: String): String
    /** Option values for a preset (print|filament|printer), merged with overrides JSON {key:value}. */
    external fun presetOptions(type: String, presetName: String): String
    /** Metadata for option keys: label, category, tooltip, type, enum values, sidetext, min/max. */
    external fun optionDefs(keysJson: String): String
    /** The settings a model can have of its own, and those a part, a modifier or a height range can: {model:[key…], part:[key…]}. */
    external fun ownKeys(): String

    // ---- the user's own presets: Orca's own files under <dataDir>/user/default, the same the desktop keeps ----
    /** The user's printers whatever vendor is loaded: [{name, parent, vendor}]. */
    external fun userPrinters(): String
    /**
     * Saves a preset with edits as one of the user's own: {type, base, name, overrides:{}} -> {ok, name, parent}.
     * name = base writes into the user's preset itself; another name makes (or replaces) the user's preset of that name.
     */
    external fun savePreset(requestJson: String): String
    /** Deletes one of the user's presets (with a printer made from scratch, the presets made for it alone) -> {ok, parent, also}. */
    external fun deletePreset(type: String, name: String): String
    /**
     * All of the user's presets, whatever printer is chosen: [{type, name, parent, vendor, known, printers:[…], settings, changed}].
     * known = false: what it is built on isn't there.
     */
    external fun ownPresets(): String
    /** The settings one of the user's presets holds itself -> {ok, settings:{key: value}}. */
    external fun ownPreset(type: String, name: String): String
    /** Gives one of the user's presets another name, in the presets that go with it too -> {ok, name, also}. The printer has to be selected again. */
    external fun renamePreset(type: String, name: String, to: String): String
    /** Copies the file of one of the user's presets to [out], as the desktop imports it. */
    external fun exportPreset(type: String, name: String, out: String): String
    /**
     * Presets exported from the desktop: {files:[path…]}, each a preset JSON or an archive of them (.orca_printer,
     * .orca_filament, .orca_bundle, .zip) -> {ok, imported:[{type, name, parent, vendor}], skipped:[{label, reason}]}.
     */
    external fun importPresets(requestJson: String): String
    /**
     * What the settings a 3MF project was saved with come to on the printer in use:
     * {path, printer, process, filaments:[{file, preset}…]} (`file`: a filament of the project, from 1; `preset`: what its slot
     * has now) -> {ok, has:false} for a file without settings, else {ok, has:true, printer, model, sameModel, nozzle, ownNozzle,
     * bedType, process:{name, layer, kind, preset, edits:{}}, filaments:[{file, name, type, colour, kind, preset, edits:{}}],
     * left:{gcode, unknown}}. `preset` is the preset of this printer to use, `edits` what the project's author changed, to go
     * on top of it; `kind` = "same" | "kin" | "near" | "none" says how near the preset comes to the project's own.
     */
    external fun projectPlan(requestJson: String): String
    /**
     * Which preset prints each spool a printer says it holds. Request `{types:[material or ""…], current:[the preset
     * of each slot…]}` → `{ok, slots:[{preset, kind: kept|picked|none|empty, have, material}]}`.
     */
    external fun matchFilaments(requestJson: String): String
    /**
     * Slice. request = {printer, process, filaments:[{preset, color, overrides:{}}], overrides:{printer:{}, print:{}, project:{}},
     * objects:[{name, path | paths[], object?, x, y, xf[9], filament, parts?:[slot…], paint?:[slot…], layers?:{quality, smooth, radius, keepMin} or {byHand: true, hand:[z, height…]},
     * config?:{}, partConfig?:[{}…], extras?:[{use, config?:{}}…], ranges?:[{from, to, config?:{}}…]}], tower?:{x, y}, output}.
     * The last four are what a model has of its own: its settings, those of its parts, which of its modifiers and other
     * unprinted volumes are used (with a modifier's settings), and its height ranges.
     */
    external fun slice(requestJson: String, progress: Progress): String
    external fun cancel()
    /**
     * A calibration test is sliced with the same call: `calib` in place of `objects`,
     * {test: temp | flow | pa_tower | pa_line | pa_pattern | retraction | max_flow | vfa, slot (from 1), start, end, step,
     * resize?, linear?, pass?, monotonic?, numbers?}. The engine puts the test's model on an empty plate and changes the
     * settings the test needs, on top of the request's own; the answer also has `calibHeight`, how tall the test stands.
     * This says what a test would start from: the settings of a slice request plus {slot} ->
     * {ok, nozzle, layer, belt, bowden, bedW, bedD, bedH, type, temp, tempLow, tempHigh, flow, maxFlow, pa, paOn, retraction}.
     */
    external fun calibInfo(requestJson: String): String
    /**
     * Before slicing: is a prime tower printed and how big, and the purge volumes. Same request, objects as
     * [{filaments:[slot…], h, config?:{}, scopes?:[{}…]}]: the model's own settings, and those of its parts, modifiers and ranges.
     */
    external fun plateInfo(requestJson: String): String
    /** The variable layer height one object would get: same request with that object alone in `objects`. */
    external fun layerProfile(requestJson: String): String
    /**
     * The plate as a 3MF project file of OrcaSlicer's own kind, as the desktop's "Save project" writes it: the settings
     * and objects of a slice request plus {output, title?} -> {ok, path, objects}.
     */
    external fun saveProject(requestJson: String): String
    /**
     * The plate's picture as PNG bytes, [size] pixels square on a clear background: {filaments:[{color}…], objects:[…]}
     * as in a slice request. Null when there is nothing to draw.
     */
    external fun platePicture(requestJson: String, size: Int): ByteArray?
    /**
     * Cut a model with a plane square to an axis, or to the third row of `frame` (whose first two are the directions of the
     * cut face), part by part: {path | paths[], object?, xf[9], axis | frame[9], pos, out, joints?} ->
     * {parts:[{side, paths[], from[], paint?, cx, cy, cz, sx, sy, sz}], dowel?, dowels?}. `paint` is the file with what was
     * painted on the model, for the faces of that piece; there is none when nothing painted is on it. With joints ([cutJoints], with their
     * points) the pieces get connectors; `dowel` is the file of a separate one and `dowels` how many it takes.
     */
    external fun cutMesh(requestJson: String): String
    /**
     * Where connectors can go on a cut that isn't made yet: the request of [cutMesh] without `out`, with joints:{type:
     * "plug" | "dowel" | "snap", shape: "round" | "square" | "hexagon", taper, size, depth, gap, count | points:[[u, v]…]} ->
     * {points:[[u, v]…], fits:[…], face:[[u, v, u, v…]…]}. u and v are the two axes after the cut axis (Z: x, y; X: y, z;
     * Y: z, x) or the first two rows of `frame`, measured from the middle of the model.
     */
    external fun cutJoints(requestJson: String): String
    /**
     * Takes a model apart without moving anything: {path | paths[], object?, by: "parts" | "shells", out, most?, together?} ->
     * {ok, pieces:[{path, from, paint?, c:[x, y, z], triangles}], paint?}, each piece a file in the model's own frame, `from` the part it came
     * out of, `c` its middle there. `paint` is the paint of each piece, or with `together` (the pieces stay one model) one file for all.
     * {ok:false, kind: "whole" | "many"} when there is nothing to take apart, or too much.
     */
    external fun splitMesh(requestJson: String): String
    /**
     * Text in a font, or the drawing of an SVG file, as a solid lying in x and y, written to `out`: {text, font, gap?, align?,
     * bold? | svg, out, size?:[x, y, z]} -> {ok, path, w, h, triangles, missing}. Without `size` it is one unit across each
     * way; w and h say how wide and tall it is in mm with text 10 mm high, or as the drawing's file has it.
     */
    external fun artMesh(requestJson: String): String
    /**
     * Bends text or a drawing along the surface of a model: {path | paths, object?, xf, file, m, at (as in a made shape, lying flat),
     * lift, out, show?, top?, pieces?:[{file, out}] (its colours, bent along with it)} -> {ok, m, at, seat: {m, at}, triangles}, or {ok:false, kind:"long"} when it doesn't go round.
     */
    external fun wrapArt(requestJson: String): String
    /**
     * Meshes the solids of a STEP file as the desktop does, one file each: {path, out, most?} -> {ok, parts:[{path, name}],
     * triangles, deflection}. The app works with those files from then on.
     */
    external fun importStep(requestJson: String): String
    /**
     * The models in files of any format libslic3r reads (STL/3MF/OBJ/AMF), [paths] one per line. [pick] -1: all of it as
     * one model, the files being its parts; k: only the k-th object of the first file (further files are parts added
     * to it); -2: every object of the first file on its own. Returns [String facts, FloatArray triangles, String info, …]
     * with one triangles + info pair per model (both null for an object with nothing printable):
     * facts = {objects, colours:["#RRGGBB"…], profiles}, info = {name, parts:[{name, triangles, filament, settings:{}}], runs:[part, paint, count…],
     * paints:[k…], filament, origin:[x, y, z], supports, seam, fuzzy, settings:{}, extras:[{name, kind, triangles, settings:{}}],
     * ranges:[{from, to, settings:{}}]}. The triangles of the extras (modifiers, negative parts, support blockers and
     * enforcers, seam shapes) follow those of the printable parts. Null when the files can't be read. A file named
     * *.orcapaint among them is what was painted on the model in the app (see paintSave).
     */
    external fun loadModels(paths: String, pick: Int): Array<Any?>?
    /**
     * Orca's auto-orient for the model in the files [paths] (one per line, [pick] as in [loadModels]) with the transform
     * [xf] (row-major 3×3). Returns the transform with the new turn applied.
     */
    external fun autoOrient(paths: String, pick: Int, xf: FloatArray): FloatArray?

    /**
     * What was tapped on one or two models of the assembly view, by Orca's own measuring, and how far apart they are.
     * Request: {picks:[{key, object, m[9], t[3], at[3], near}…]}, see `measure` in orcacore.cpp. Returns {ok, features:[{type:
     * point|edge|circle|plane, …}], distance?, middles?, angle?, across?}. No picks: what it keeps ready is let go.
     */
    external fun measure(requestJson: String): String

    // ---- painting on a model: one at a time, kept loaded in the engine between calls ----
    /**
     * Starts painting on a plate object: its entry of a slice request plus `filaments` (how many slots there are).
     * Colours painted in its file come in as the slots they print with. Returns {ok, parts, triangles, has:[bool×4]}.
     */
    external fun paintOpen(requestJson: String): String
    /**
     * One step of painting, then the model as it looks after it, written into [out] (a direct buffer in native byte
     * order): 7 floats per triangle corner (position, normal, colour number). [opJson] = {op, kind, tool, state,
     * radius, angle, end}: op "show" (only picks the kind: 0 colour, 1 supports, 2 seam, 3 fuzzy skin), "stroke"
     * (the finger went along [rays]: origin + direction per point, in the model's own frame; tool 0 brush, 1 smart
     * fill, 2 same-colour fill; state 0 erases), "undo", "redo", "clear", "overhangs".
     * Returns {ok, kind, floats | need (the bytes [out] has to hold), triangles, undo, redo, changed, has:[bool×4]}.
     */
    external fun paintApply(opJson: String, rays: FloatArray?, out: java.nio.ByteBuffer?): String
    /** Writes what is painted to a paint file. Returns {ok, colours:[slot…], supports, enforcers, seam, fuzzy}. */
    external fun paintSave(path: String): String
    external fun paintClose()
}

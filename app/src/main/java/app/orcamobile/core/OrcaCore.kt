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
    /** [{name, models:[{model, name, nozzles:[..], family, cover?}]}] for one vendor or all vendors list when vendor empty. */
    external fun vendors(): String
    external fun printerModels(vendor: String): String
    /** Loads the vendor if needed and selects the printer preset. Returns bed + compatible presets. */
    external fun selectPrinter(vendor: String, printerPreset: String): String
    /** Option values for a preset (print|filament|printer), merged with overrides JSON {key:value}. */
    external fun presetOptions(type: String, presetName: String): String
    /** Metadata for option keys: label, category, tooltip, type, enum values, sidetext, min/max. */
    external fun optionDefs(keysJson: String): String
    /** Slice. request = {printer, filament, process, overrides:{printer:{},filament:{},process:{}}, objects:[{path,x,y,rotZ,scale}], output} */
    external fun slice(requestJson: String, progress: Progress): String
    external fun cancel()
}

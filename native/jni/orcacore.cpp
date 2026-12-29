// JNI bridge between Orca Mobile (Kotlin) and OrcaSlicer's libslic3r.
// Every entry point returns JSON text. Licensed AGPL-3.0 like OrcaSlicer.

#include <jni.h>
#include <android/log.h>
#include <malloc.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <functional>
#include <limits>
#include <memory>
#include <mutex>
#include <map>
#include <set>
#include <sstream>
#include <string>

#include <boost/algorithm/string/case_conv.hpp>
#include <boost/algorithm/string/predicate.hpp>
#include <boost/algorithm/string/replace.hpp>
#include <boost/algorithm/string/trim.hpp>
#include <boost/filesystem.hpp>
#include <boost/log/core.hpp>
#include <boost/nowide/convert.hpp>
#include <boost/nowide/fstream.hpp>
#include <boost/log/expressions.hpp>
#include <boost/log/trivial.hpp>
#include <nlohmann/json.hpp>

#include "libslic3r/libslic3r.h"
#include "libslic3r/AppConfig.hpp"
#include "libslic3r/libslic3r_version.h"
#include "libslic3r/Utils.hpp"
#include "libslic3r/MeshBoolean.hpp"
#include "libslic3r/Model.hpp"
#include "libslic3r/Print.hpp"
#include "libslic3r/PrintConfig.hpp"
#include "libslic3r/Preset.hpp"
#include "libslic3r/PresetBundle.hpp"
#include "libslic3r/GCode/GCodeProcessor.hpp"
#include "libslic3r/GCode/ThumbnailData.hpp"
#include "libslic3r/BoundingBox.hpp"
#include "libslic3r/Geometry.hpp"
#include "libslic3r/Orient.hpp"
#include "libslic3r/FlushVolCalc.hpp"
#include "libslic3r/Slicing.hpp"
#include "libslic3r/TriangleMesh.hpp"
#include "libslic3r/TriangleMeshSlicer.hpp"
#include "libslic3r/GCode/WipeTowerEstimate.hpp"
#include "libslic3r/miniz_extension.hpp"
#include "libslic3r/Format/bbs_3mf.hpp"
#include "libslic3r/Format/STEP.hpp"
#include "libslic3r/AABBTreeIndirect.hpp"
#include "libslic3r/TriangleSelector.hpp"
#include "libslic3r/Flow.hpp"
#include "libslic3r/calib.hpp"
#include "libslic3r/ClipperUtils.hpp"
#include "libslic3r/Triangulation.hpp"
#include "libslic3r/Emboss.hpp"
#include "libslic3r/NSVGUtils.hpp"
#include "libslic3r/Measure.hpp"

using json = nlohmann::json;
using namespace Slic3r;
namespace fs = boost::filesystem;

// libslic3r's flush-volume calculator calls this, but OrcaSlicer defines it in its desktop GUI
// (slic3r/Utils/ColorSpaceConvert.cpp), which isn't part of this build. Same code as there.
void RGB2HSV(float r, float g, float b, float* h, float* s, float* v)
{
    float Cmax = std::max(std::max(r, g), b);
    float Cmin = std::min(std::min(r, g), b);
    float delta = Cmax - Cmin;
    if (std::abs(delta) < 0.001) *h = 0.f;
    else if (Cmax == r) *h = 60.f * fmod((g - b) / delta, 6.f);
    else if (Cmax == g) *h = 60.f * ((b - r) / delta + 2);
    else *h = 60.f * ((r - g) / delta + 4);
    *s = std::abs(Cmax) < 0.001 ? 0.f : delta / Cmax;
    *v = Cmax;
}

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "OrcaCore", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "OrcaCore", __VA_ARGS__)

namespace {

JavaVM*                       g_vm = nullptr;
std::mutex                    g_mutex;   // serialises bundle access + slicing
std::unique_ptr<PresetBundle> g_bundle;
std::string                   g_vendor;  // vendor currently loaded into g_bundle
// A brand that is only being looked at in the printer picker. It is loaded beside the one in use,
// never in its place: everything else here works with g_bundle and must find the chosen printer in it.
std::unique_ptr<PresetBundle> g_browse;
std::string                   g_browse_vendor;
fs::path                      g_profiles;
std::atomic<Print*>           g_print{nullptr};

std::string jstr(JNIEnv* env, jstring s)
{
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

jstring out(JNIEnv* env, const json& j) { return env->NewStringUTF(j.dump(-1, ' ', false, json::error_handler_t::replace).c_str()); }

json err(const std::string& msg) { return json{{"ok", false}, {"error", msg}}; }

const char* type_name(ConfigOptionType t)
{
    switch (t) {
    case coFloat: return "float";            case coFloats: return "floats";
    case coInt: return "int";                case coInts: return "ints";
    case coString: return "string";          case coStrings: return "strings";
    case coPercent: return "percent";        case coPercents: return "percents";
    case coFloatOrPercent: return "floatOrPercent"; case coFloatsOrPercents: return "floatsOrPercents";
    case coPoint: return "point";            case coPoints: return "points";
    case coPoint3: return "point3";
    case coBool: return "bool";              case coBools: return "bools";
    case coEnum: return "enum";              case coEnums: return "enums";
    default: return "none";
    }
}

void drop_browse()
{
    g_browse.reset();
    g_browse_vendor.clear();
}

// Load the Orca filament library plus one vendor. Caches (.opc) are written next to the JSON.
std::unique_ptr<PresetBundle> load_vendor(const std::string& vendor)
{
    auto b = std::make_unique<PresetBundle>();
    b->set_generate_vendor_caches(true);
    std::vector<PresetBundle::VendorSource> vs{{PresetBundle::ORCA_FILAMENT_LIBRARY, g_profiles}};
    if (vendor != PresetBundle::ORCA_FILAMENT_LIBRARY) vs.push_back({vendor, g_profiles});
    std::vector<std::string> failed;
    auto res = b->load_vendors(vs, ForwardCompatibilitySubstitutionRule::EnableSilent, true, nullptr, &failed);
    if (!failed.empty()) throw Slic3r::RuntimeError("Couldn't load profiles for " + vendor + ": " + res.second);
    // What the user saved or imported (see "the user's own presets" below). Those built on a preset
    // of another vendor stay on disk and come in when that vendor is the one loaded.
    try {
        b->load_user_presets(DEFAULT_USER_FOLDER_NAME, ForwardCompatibilitySubstitutionRule::EnableSilent);
    } catch (const std::exception& e) {
        LOGE("user presets: %s", e.what());
    }
    return b;
}

// Makes `vendor` the brand in use. One that was just looked at in the picker is taken over as it
// is; otherwise what the picker holds is let go first, so that no more than two are ever loaded.
void ensure_vendor(const std::string& vendor)
{
    if (g_bundle && g_vendor == vendor) return;
    std::unique_ptr<PresetBundle> b;
    if (g_browse && g_browse_vendor == vendor) b = std::move(g_browse);
    drop_browse();
    if (!b) b = load_vendor(vendor);
    g_bundle = std::move(b);
    g_vendor = vendor;
}

// The presets of a brand for the printer picker to list, without touching the brand in use.
PresetBundle& browse_vendor(const std::string& vendor)
{
    if (g_bundle && g_vendor == vendor) return *g_bundle;
    if (!g_browse || g_browse_vendor != vendor) {
        drop_browse();
        g_browse = load_vendor(vendor);
        g_browse_vendor = vendor;
    }
    return *g_browse;
}

std::string printer_model_of(const Preset& p)
{
    if (auto* o = p.config.option<ConfigOptionString>("printer_model")) return o->value;
    return {};
}

bool listable(const Preset& p) { return p.is_system && p.is_visible && !p.is_default; }

// Saved or imported by the user, as opposed to shipped with Orca.
bool is_own(const Preset& p) { return !p.is_system && !p.is_default && !p.is_project_embedded; }

// select_preset_by_name() settles for the first preset of the list when it doesn't know the name.
// Nothing here may quietly work with another preset than the one asked for.
bool select_exact(PresetCollection& c, const std::string& name)
{
    const Preset* p = c.find_preset(name, false, true);
    if (!p || !p->is_visible) return false;
    const std::string found = p->name;   // a preset Orca renamed is found under its new name
    c.select_preset_by_name(found, true);
    return c.get_selected_preset().name == found;
}

// The presets of a collection that suit the selected printer: the user's own first, then Orca's.
json compatible_names(const PresetCollection& c, json& own)
{
    json names = json::array();
    own = json::array();
    for (const Preset& p : c)
        if (is_own(p) && p.is_visible && p.is_compatible) { names.push_back(p.name); own.push_back(p.name); }
    for (const Preset& p : c)
        if (listable(p) && p.is_compatible) names.push_back(p.name);
    return names;
}

json bed_of(const DynamicPrintConfig& cfg)
{
    BoundingBoxf bb;
    if (auto* area = cfg.option<ConfigOptionPoints>("printable_area"))
        for (const Vec2d& pt : area->values) bb.merge(pt);
    double h = cfg.has("printable_height") ? cfg.opt_float("printable_height") : 250.;
    if (!bb.defined) bb = BoundingBoxf(Vec2d(0, 0), Vec2d(220, 220));
    return json{{"w", bb.size().x()}, {"d", bb.size().y()}, {"h", h}, {"x0", bb.min.x()}, {"y0", bb.min.y()},
                // a belt that carries the print away takes one longer than itself (PartPlate::belt_open_y)
                {"endless", cfg.has("belt_printer") && cfg.opt_bool("belt_printer") && cfg.has("belt_printer_infinite_y") && cfg.opt_bool("belt_printer_infinite_y")}};
}

PresetCollection& collection(const std::string& type)
{
    if (type == "printer") return g_bundle->printers;
    if (type == "filament") return g_bundle->filaments;
    return g_bundle->prints;
}

struct JniProgress {
    jobject listener;
    jmethodID method;
    int last = -1;
    void operator()(int percent, const std::string& msg)
    {
        if (percent == last && msg.empty()) return;
        last = percent;
        JNIEnv* env = nullptr;
        bool attached = false;
        if (g_vm->GetEnv((void**)&env, JNI_VERSION_1_6) != JNI_OK) {
            if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
            attached = true;
        }
        jstring s = env->NewStringUTF(msg.c_str());
        env->CallVoidMethod(listener, method, (jint)percent, s);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(s);
        if (attached) g_vm->DetachCurrentThread();
    }
};

// Apply one user edit. Per-extruder / per-variant vector options keep their length: a single value is
// written to every slot (the phone UI edits "the" value, Orca stores one per nozzle variant).
void apply_override(DynamicPrintConfig& cfg, const std::string& key, const std::string& value)
{
    try {
        const ConfigOptionDef* def = print_config_def.get(key);
        if (!def) return;
        ConfigOption* opt = cfg.option(key, true);
        const bool fill = opt->is_vector() && def->type != coPoints && def->type != coStrings
                          && value.find(',') == std::string::npos;
        if (fill) {
            auto* vec = static_cast<ConfigOptionVectorBase*>(opt);
            std::unique_ptr<ConfigOption> tmp(def->create_empty_option());
            if (!tmp->deserialize(value, false)) throw Slic3r::RuntimeError("bad value");
            auto* tv = static_cast<ConfigOptionVectorBase*>(tmp.get());
            if (tv->size() == 0) return;
            if (vec->size() == 0) vec->resize(1, tmp.get());
            for (size_t i = 0; i < vec->size(); ++i) vec->set_at(tmp.get(), i, 0);
        } else {
            ConfigSubstitutionContext ctx(ForwardCompatibilitySubstitutionRule::Disable);
            cfg.set_deserialize(key, value, ctx);
        }
    } catch (const std::exception& e) {
        LOGE("override %s=%s: %s", key.c_str(), value.c_str(), e.what());
    }
}

// One edit of filament slot `idx` on the assembled config, where every filament option holds one
// value per slot. Options the engine keeps as a single value follow the first slot, like on desktop.
void apply_override_at(DynamicPrintConfig& cfg, const std::string& key, const std::string& value, const std::vector<size_t>& cols, size_t count)
{
    if (cols.empty()) return;
    try {
        const ConfigOptionDef* def = print_config_def.get(key);
        if (!def) return;
        ConfigOption* opt = cfg.option(key, true);
        if (!opt->is_vector()) {
            if (cols.front() == 0) apply_override(cfg, key, value);
            return;
        }
        auto* vec = static_cast<ConfigOptionVectorBase*>(opt);
        std::unique_ptr<ConfigOption> tmp(def->create_empty_option());
        if (!tmp->deserialize(value, false)) throw Slic3r::RuntimeError("bad value");
        if (static_cast<ConfigOptionVectorBase*>(tmp.get())->size() == 0) return;
        const size_t need = std::max(count, *std::max_element(cols.begin(), cols.end()) + 1);
        if (vec->size() < need) vec->resize(need, vec->size() == 0 ? tmp.get() : nullptr);
        for (size_t c : cols) vec->set_at(tmp.get(), c, 0);
    } catch (const std::exception& e) {
        LOGE("override[%zu] %s=%s: %s", cols.front(), key.c_str(), value.c_str(), e.what());
    }
}

// Where filament `idx` keeps its value of `key` in the config Print::apply() takes. Options that
// differ per extruder variant hold one value per (filament, variant) there, and filament_self_index
// names the filament of each; every other filament option has one value per filament.
std::vector<size_t> slot_columns(const DynamicPrintConfig& cfg, const std::string& key, size_t idx)
{
    if (!filament_options_with_variant.count(key)) return {idx};
    std::vector<size_t> cols;
    if (auto* self = cfg.option<ConfigOptionInts>("filament_self_index"))
        for (size_t c = 0; c < self->values.size(); ++c)
            if (self->values[c] == int(idx) + 1) cols.push_back(c);
    if (cols.empty()) cols.push_back(idx);
    return cols;
}

bool is_bbl(const DynamicPrintConfig& cfg)
{
    auto* o = cfg.option<ConfigOptionString>("printer_model");
    return o && o->value.compare(0, 9, "Bambu Lab") == 0;
}

struct Rgba { unsigned char r = 255, g = 255, b = 255, a = 255; };

Rgba parse_colour(const std::string& s)
{
    Rgba c;
    if (s.size() >= 7 && s[0] == '#') {
        try {
            auto hex = [&](size_t i) { return (unsigned char)std::stoul(s.substr(i, 2), nullptr, 16); };
            c.r = hex(1); c.g = hex(3); c.b = hex(5);
            if (s.size() >= 9) c.a = hex(7);
        } catch (const std::exception&) {}
    }
    return c;
}

// The least each filament has to push through a nozzle, as the desktop flushing dialog works it out
// (Plater.cpp, get_min_flush_volumes).
std::vector<int> min_flush_volumes(const DynamicPrintConfig& cfg, size_t nozzle, size_t count)
{
    int nozzle_volume = 0;
    if (const ConfigOption* o = cfg.option("nozzle_volume")) {
        if (auto* v = dynamic_cast<const ConfigOptionFloatsNullable*>(o); v && !v->values.empty()) nozzle_volume = (int)v->get_at(nozzle);
        else if (auto* w = dynamic_cast<const ConfigOptionFloats*>(o); w && !w->values.empty()) nozzle_volume = (int)w->get_at(nozzle);
    }
    int level = 0;
    if (auto* o = cfg.option<ConfigOptionInt>("enable_long_retraction_when_cut")) level = o->value;
    bool machine_on = false;
    if (auto* o = cfg.option<ConfigOptionBools>("long_retractions_when_cut"); o && nozzle < o->values.size()) machine_on = o->values[nozzle] == 1;
    std::vector<double> fil_dist, machine_dist;
    std::vector<unsigned char> fil_on;
    if (auto* o = cfg.option<ConfigOptionFloats>("filament_retraction_distances_when_cut")) fil_dist = o->values;
    if (auto* o = cfg.option<ConfigOptionFloats>("retraction_distances_when_cut")) machine_dist = o->values;
    if (auto* o = cfg.option<ConfigOptionBools>("filament_long_retractions_when_cut")) fil_on = o->values;
    fil_dist.resize(count, fil_dist.empty() ? 18.0 : fil_dist.front());
    fil_on.resize(count, fil_on.empty() ? 0 : fil_on.front());
    const double machine = nozzle < machine_dist.size() ? machine_dist[nozzle] : 18.0;
    std::vector<int> out;
    for (size_t i = 0; i < count; ++i) {
        int retract = level && machine_on ? (int)machine : 0;
        if (fil_on[i] == 0) retract = 0;
        else if (fil_on[i] == 1 && level == LongRectrationLevel::EnableFilament)
            retract = std::isnan(fil_dist[i]) ? (int)machine : (int)fil_dist[i];
        out.push_back(nozzle_volume - int(PI * 1.75 * 1.75 / 4 * retract));
    }
    return out;
}

// Purge volumes for every filament pair, from the colours: the desktop "Auto-calc" of the flushing dialog.
// Layout: one count x count block per nozzle, row = filament leaving, column = filament arriving.
std::vector<double> auto_flush_matrix(const DynamicPrintConfig& cfg, const std::vector<std::string>& colours, int nozzles)
{
    const size_t n = colours.size();
    std::vector<double> m(n * n * nozzles, 0.);
    std::vector<unsigned char> support;
    if (auto* o = cfg.option<ConfigOptionBools>("filament_is_support")) support = o->values;
    support.resize(n, 0);
    std::vector<Rgba> rgba;
    for (const std::string& c : colours) rgba.push_back(parse_colour(c));
    for (int e = 0; e < nozzles; ++e) {
        int dataset = 0;
        if (auto* o = cfg.option<ConfigOptionIntsNullable>("nozzle_flush_dataset"); o && !o->values.empty()) dataset = o->get_at(e);
        const std::vector<int> mins = min_flush_volumes(cfg, e, n);
        for (size_t from = 0; from < n; ++from)
            for (size_t to = 0; to < n; ++to) {
                if (from == to) continue;
                int v;
                if (support[to]) v = g_flush_volume_to_support;
                else {
                    FlushVolCalculator calc(mins[from], g_max_flush_volume, dataset);
                    v = calc.calc_flush_vol(rgba[from].a, rgba[from].r, rgba[from].g, rgba[from].b, rgba[to].a, rgba[to].r, rgba[to].g, rgba[to].b);
                    if (support[from]) v = std::max(v, g_min_flush_volume_from_support);
                }
                m[e * n * n + from * n + to] = v;
            }
    }
    return m;
}

struct Setup {
    // One value per filament: what the estimates, the model helpers and the app's own questions read.
    DynamicPrintConfig  config;
    // The same settings the way the desktop hands them to Print::apply(): one value per filament
    // *variant*, with filament_self_index telling which filament each belongs to. The G-code
    // generator finds a filament's own values through that index, so slicing must use this one.
    DynamicPrintConfig  for_print;
    size_t              filaments = 1;
    int                 nozzles   = 1;
    std::vector<double> auto_flush;   // filaments x filaments, what Orca works out before the user's own volumes
};

// Printer + process + filament slots + the user's edits, resolved the way the desktop does before it slices.
// Request: {printer, process, filaments:[{preset, color, overrides:{}}], overrides:{printer,print,project},
//           flushEdits?:[[from, to, mm3]…], tower?:{x,y}}
Setup build_config(const json& req)
{
    if (!g_bundle) throw Slic3r::RuntimeError("Pick a printer first");
    const std::string printer = req.at("printer"), process = req.at("process");
    std::vector<std::string> names, colours;
    std::vector<json> slot_edits;
    if (req.contains("filaments"))
        for (auto& f : req["filaments"]) {
            names.push_back(f.at("preset").get<std::string>());
            colours.push_back(f.value("color", std::string("#F2F2F2")));
            slot_edits.push_back(f.contains("overrides") ? f["overrides"] : json::object());
        }
    if (names.empty()) throw Slic3r::RuntimeError("Pick a filament first");
    const size_t n = names.size();

    if (!select_exact(g_bundle->printers, printer)) throw Slic3r::RuntimeError("The printer preset \"" + printer + "\" is gone. Choose the printer again.");
    g_bundle->update_compatible(PresetSelectCompatibleType::Never);
    if (!select_exact(g_bundle->prints, process)) throw Slic3r::RuntimeError("The process preset \"" + process + "\" is gone. Choose another under Process.");
    for (std::string& name : names) {
        const Preset* p = g_bundle->filaments.find_preset(name, false, true);
        if (!p) throw Slic3r::RuntimeError("The filament preset \"" + name + "\" is gone. Choose another under Filament.");
        name = p->name;
    }
    if (!select_exact(g_bundle->filaments, names.front())) throw Slic3r::RuntimeError("The filament preset \"" + names.front() + "\" is gone. Choose another under Filament.");
    g_bundle->filament_presets = names;

    // select_preset_by_name(force) reset the edited presets; put the user's edits on top so
    // full_config() resolves them exactly like desktop edits.
    auto apply_ovr = [&](DynamicPrintConfig& cfg, const char* key) {
        if (!req.contains("overrides") || !req["overrides"].contains(key)) return;
        for (auto& [k, v] : req["overrides"][key].items()) apply_override(cfg, k, v.get<std::string>());
    };
    apply_ovr(g_bundle->printers.get_edited_preset().config, "printer");
    apply_ovr(g_bundle->prints.get_edited_preset().config, "print");
    // A single filament is the edited preset, as on desktop. With several, two slots may share one
    // preset and still differ, so their edits go on the assembled config below.
    if (n == 1)
        for (auto& [k, v] : slot_edits[0].items()) apply_override(g_bundle->filaments.get_edited_preset().config, k, v.get<std::string>());

    const int nozzles = std::max(1, g_bundle->get_printer_extruder_count());
    DynamicPrintConfig& pc = g_bundle->project_config;
    pc.apply_only(FullPrintConfig::defaults(), pc.keys());   // nothing left over from the previous request
    pc.option<ConfigOptionEnum<BedType>>("curr_bed_type", true)->value = g_bundle->printers.get_edited_preset().get_default_bed_type(g_bundle.get());
    pc.option<ConfigOptionStrings>("filament_colour", true)->values = colours;
    pc.option<ConfigOptionStrings>("filament_multi_colour", true)->values = colours;
    pc.option<ConfigOptionStrings>("filament_colour_type", true)->values.assign(n, "1");
    {
        // Filament i sits on tool i of a tool changer and on the only nozzle everywhere else; the
        // engine regroups them itself where a printer allows it.
        std::vector<int>& map = pc.option<ConfigOptionInts>("filament_map", true)->values;
        map.assign(n, 1);
        for (size_t i = 0; i < n && int(i) < nozzles; ++i) map[i] = int(i) + 1;
    }
    pc.option<ConfigOptionInts>("filament_nozzle_map", true)->values.assign(n, 0);
    pc.option<ConfigOptionInts>("filament_volume_map", true)->values.assign(n, (int)nvtStandard);
    pc.option<ConfigOptionFloats>("flush_multiplier", true)->values.assign(nozzles, 1.);
    pc.option<ConfigOptionFloats>("flush_volumes_vector", true)->values.assign(2 * n, 140.);
    pc.option<ConfigOptionFloats>("flush_volumes_matrix", true)->values.assign(n * n * nozzles, 0.);
    apply_ovr(pc, "project");

    Setup s;
    s.filaments = n;
    s.nozzles   = nozzles;
    s.config    = g_bundle->full_config();
    s.for_print = g_bundle->full_config(false);
    DynamicPrintConfig& config = s.config;
    if (n > 1)
        for (size_t i = 0; i < n; ++i)
            for (auto& [k, v] : slot_edits[i].items()) {
                apply_override_at(config, k, v.get<std::string>(), {i}, n);
                apply_override_at(s.for_print, k, v.get<std::string>(), slot_columns(s.for_print, k, i), n);
            }
    for (DynamicPrintConfig* c : {&s.config, &s.for_print})
        if (auto* nv = c->option<ConfigOptionEnumsGeneric>("nozzle_volume_type", true); nv->values.empty())
            nv->values.resize(nozzles, nvtStandard);

    std::vector<double> flush = auto_flush_matrix(config, colours, nozzles);
    s.auto_flush.assign(flush.begin(), flush.begin() + n * n);
    // Volumes the user typed over the automatic ones, as on the desktop flushing dialog.
    if (req.contains("flushEdits") && req["flushEdits"].is_array())
        for (auto& e : req["flushEdits"]) {
            if (!e.is_array() || e.size() != 3) continue;
            const int from = e[0].get<int>(), to = e[1].get<int>();
            if (from < 0 || to < 0 || from >= (int)n || to >= (int)n || from == to) continue;
            for (int x = 0; x < nozzles; ++x) flush[x * n * n + from * n + to] = std::max(0., e[2].get<double>());
        }
    for (DynamicPrintConfig* c : {&s.config, &s.for_print}) {
        c->option<ConfigOptionFloats>("flush_volumes_matrix", true)->values = flush;
        if (req.contains("tower") && req["tower"].is_object()) {
            c->option<ConfigOptionFloats>("wipe_tower_x", true)->values = {req["tower"].value("x", 0.)};
            c->option<ConfigOptionFloats>("wipe_tower_y", true)->values = {req["tower"].value("y", 0.)};
        }
    }
    return s;
}

Matrix3d read_xf(const json& o)
{
    Matrix3d m = Matrix3d::Identity();
    if (o.contains("xf") && o["xf"].size() == 9)
        for (int i = 0; i < 9; ++i) m(i / 3, i % 3) = o["xf"][i].get<double>();
    return m;
}

// The files of one plate object: "paths" when it is made of several (files that share one frame of
// reference, kept where they are as the parts of one model), else "path".
std::vector<std::string> sources_of(const json& o)
{
    std::vector<std::string> v;
    if (o.contains("paths") && o["paths"].is_array())
        for (auto& p : o["paths"]) v.push_back(p.get<std::string>());
    if (v.empty()) v.push_back(o.at("path").get<std::string>());
    return v;
}

std::vector<std::string> split_lines(const std::string& s)
{
    std::vector<std::string> v;
    size_t from = 0;
    while (from <= s.size()) {
        size_t to = s.find('\n', from);
        if (to == std::string::npos) to = s.size();
        if (to > from) v.push_back(s.substr(from, to - from));
        from = to + 1;
    }
    return v;
}

// What a project file says about its plates: their names in order, and for each of the file's
// objects the plate it stands on (-1 when the file doesn't say). Empty for a file without plates.
// `own` is what each plate prints with in place of the project's settings, and `locked` whether its
// layout is to be left alone.
struct FilePlates {
    std::vector<std::string> names;
    std::vector<json>        own;
    std::vector<bool>        locked;
    std::vector<int>         of;
};

// Files already read during one request: a plate often holds several objects out of one file.
// The settings a plate can have of its own, as the desktop's plate settings have them and the app offers.
const char* const PLATE_KEYS[] = {"curr_bed_type", "print_sequence", "spiral_mode",
                                  "first_layer_print_sequence", "other_layers_print_sequence", "other_layers_print_sequence_nums",
                                  "filament_map_mode", "filament_map"};

struct FileCache {
    std::map<std::string, std::unique_ptr<Model>> models;
    std::map<std::string, FilePlates>             plates;
};

// The model files the app offers to open. OrcaSlicer's reader goes by the file's ending and knows more of them (glTF,
// FBX, Draco), through libraries with known flaws in how they read a damaged file: those never get that far. The
// app's own calibration models are Draco files, and don't come through here.
bool is_model_file(const std::string& path)
{
    for (const char* end : {".stl", ".step", ".stp", ".3mf", ".obj", ".amf"})
        if (boost::algorithm::iends_with(path, end)) return true;
    return false;
}

const Model& read_file(const std::string& path, FileCache& cache)
{
    auto it = cache.models.find(path);
    if (it == cache.models.end()) {
        if (!is_model_file(path)) throw Slic3r::RuntimeError("This kind of file can't be opened");
        PlateDataPtrs plates;
        // LoadModel is what makes the 3MF readers import geometry.
        it = cache.models.emplace(path, std::unique_ptr<Model>(new Model(Model::read_from_file(
                 path, nullptr, nullptr, LoadStrategy::LoadModel | LoadStrategy::AddDefaultInstances, &plates)))).first;
        // A plate lists its objects by the numbers they have in the file; the reader leaves each
        // object's instance with the id its plate entry carries, which is what tells them apart here.
        FilePlates& info = cache.plates[path];
        std::map<size_t, int> plate_of_id;
        for (size_t k = 0; k < plates.size(); ++k) {
            info.names.push_back(plates[k]->plate_name);
            json own = json::object();
            for (const char* key : PLATE_KEYS)
                if (plates[k]->config.has(key)) own[key] = plates[k]->config.opt_serialize(key);
            info.own.push_back(own);
            info.locked.push_back(plates[k]->locked);
            for (const auto& entry : plates[k]->obj_inst_map)
                if (entry.second.second > 0) plate_of_id.emplace((size_t)entry.second.second, (int)k);
        }
        for (const ModelObject* mo : it->second->objects) {
            int plate = -1;
            if (!mo->instances.empty()) {
                auto found = plate_of_id.find(mo->instances.front()->loaded_id);
                if (found != plate_of_id.end()) plate = found->second;
            }
            info.of.push_back(plate);
        }
        release_PlateData_list(plates);
    }
    return *it->second;
}

// The plates of a file that was read (see read_file).
const FilePlates& file_plates(const std::string& path, FileCache& cache)
{
    static const FilePlates none;
    auto it = cache.plates.find(path);
    return it == cache.plates.end() ? none : it->second;
}

// ---------------------------------------------------------------- what is painted on a model
// Orca stores four kinds of painting on the triangles of a part; the app numbers them like this.
enum PaintKind { pkColour = 0, pkSupport = 1, pkSeam = 2, pkFuzzy = 3, pkCount = 4 };
const char PAINT_LETTERS[pkCount] = {'c', 's', 'm', 'f'};

FacetsAnnotation& annotation(ModelVolume& v, int kind)
{
    switch (kind) {
    case pkSupport: return v.supported_facets;
    case pkSeam:    return v.seam_facets;
    case pkFuzzy:   return v.fuzzy_skin_facets;
    default:        return v.mmu_segmentation_facets;
    }
}
const FacetsAnnotation& annotation(const ModelVolume& v, int kind) { return annotation(const_cast<ModelVolume&>(v), kind); }

// What was painted in the app lives in a file of its own beside the files the shape comes from, so
// those stay as the user gave them. It is one of the object's files, told apart by its name.
bool is_paint_file(const std::string& path) { return boost::algorithm::iends_with(path, ".orcapaint"); }

std::vector<std::string> model_files(const std::vector<std::string>& paths)
{
    std::vector<std::string> v;
    for (const std::string& p : paths) if (!is_paint_file(p)) v.push_back(p);
    return v;
}

// The paint file: a line "orcapaint 1", then for every printable part "part <index> <triangles>"
// followed by one line per painted triangle, "<kind letter> <triangle> <code>", the code being the
// text Orca itself writes into a 3MF for that triangle (how it is split, and the state of each piece).
bool write_paint(const ModelObject& mo, const std::string& path)
{
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    out << "orcapaint 1\n";
    int index = 0;
    for (const ModelVolume* v : mo.volumes) {
        if (!v->is_model_part()) continue;
        out << "part " << index++ << ' ' << v->mesh().its.indices.size() << '\n';
        for (int kind = 0; kind < pkCount; ++kind) {
            const FacetsAnnotation& a = annotation(*v, kind);
            for (const auto& entry : a.get_data().triangles_to_split) {
                const std::string code = a.get_triangle_as_string(entry.triangle_idx);
                if (!code.empty()) out << PAINT_LETTERS[kind] << ' ' << entry.triangle_idx << ' ' << code << '\n';
            }
        }
    }
    out.flush();
    return bool(out);
}

// Puts the paint of a paint file on the model. A part the file lists gets exactly what the file
// says, in place of anything its own file painted on it; a part whose triangle count no longer
// matches (the shape under the paint changed) is left alone, as is one the file doesn't list.
void read_paint(ModelObject& mo, const std::string& path)
{
    std::ifstream in(path, std::ios::binary);
    std::string line;
    if (!in || !std::getline(in, line) || line.compare(0, 11, "orcapaint 1") != 0) {
        LOGE("paint file %s: not readable", path.c_str());
        return;
    }
    std::vector<ModelVolume*> parts;
    for (ModelVolume* v : mo.volumes) if (v->is_model_part()) parts.push_back(v);
    ModelVolume* v = nullptr;
    long count = 0, last[pkCount] = {};
    while (std::getline(in, line)) {
        while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) line.pop_back();
        if (line.size() < 5) continue;
        if (line.compare(0, 5, "part ") == 0) {
            int index = -1; long triangles = -1;
            v = nullptr;
            if (sscanf(line.c_str() + 5, "%d %ld", &index, &triangles) == 2 && index >= 0 && index < (int)parts.size()
                && (long)parts[index]->mesh().its.indices.size() == triangles) {
                v = parts[index];
                count = triangles;
                for (int kind = 0; kind < pkCount; ++kind) {
                    annotation(*v, kind).set_data(TriangleSelector::TriangleSplittingData());
                    last[kind] = -1;
                }
            } else
                LOGE("paint file %s: part %d doesn't match the model any more", path.c_str(), index);
            continue;
        }
        if (!v || line[1] != ' ') continue;
        int kind = -1;
        for (int k = 0; k < pkCount; ++k) if (line[0] == PAINT_LETTERS[k]) kind = k;
        if (kind < 0) continue;
        char* end = nullptr;
        const long triangle = strtol(line.c_str() + 2, &end, 10);
        // the engine takes the triangles of a part in rising order, and trusts the code to be hexadecimal
        if (end == line.c_str() + 2 || *end != ' ' || triangle <= last[kind] || triangle >= count) continue;
        const std::string code(end + 1);
        if (code.empty() || code.find_first_not_of("0123456789ABCDEF") != std::string::npos) continue;
        annotation(*v, kind).set_triangle_from_string((int)triangle, code);
        last[kind] = triangle;
    }
    for (ModelVolume* part : parts)
        for (int kind = 0; kind < pkCount; ++kind) annotation(*part, kind).shrink_to_fit();
}

// What a file says about an object besides its shape.
struct FileFacts {
    int   filament = 0;             // the filament number the file gives the object, 0 = none
    Vec3d origin = Vec3d::Zero();   // where its centre sits in the file's own coordinates
    int   plate = -1;               // which of the file's plates it stands on, -1 = the file doesn't say
    std::vector<double> layers;   // layer heights drawn by hand: z, height, going up
    // of each volume that isn't a printed part, in the order they have in the model: how the file turned and sized
    // it (its linear part), and which of the model's objects it is in
    std::vector<std::pair<Matrix3d, size_t>> extras;
    std::vector<size_t> file_of;   // which of the model's files each of those objects is from
    // how it stands in the assembly view, from the frame of the model's mesh; only what the file says of a single object
    bool        assembled = false;
    Transform3d stance = Transform3d::Identity();
    bool        stance_as_placed = false;   // the same as it stands on its plate: nobody has put it together
};

// ---------------------------------------------------------------- settings of a model's own
// What a single model, one of its parts, a modifier or a height range can be given of its own. The
// desktop's rule (SettingsFactory::get_options): everything a region is printed with for all four,
// what an object is printed with as well for the model, and the layer height for a height range.
// The filament of a model and of its parts is not among them: the app has those itself (`filament`,
// `parts`). A modifier's is, as "extruder": it is one of the things a modifier changes.
enum SettingScope { ssModel, ssPart, ssModifier, ssRange };

const std::set<std::string>& static_keys(bool of_object)
{
    static const std::set<std::string> region = [] { const t_config_option_keys k = PrintRegionConfig().keys(); return std::set<std::string>(k.begin(), k.end()); }();
    static const std::set<std::string> object = [] { const t_config_option_keys k = PrintObjectConfig().keys(); return std::set<std::string>(k.begin(), k.end()); }();
    return of_object ? object : region;
}

bool scope_takes(SettingScope scope, const std::string& key)
{
    if (key == "extruder") return scope == ssModifier;
    // which nozzle variant each value of the process belongs to: bookkeeping, not a setting
    if (key == "print_extruder_id" || key == "print_extruder_variant") return false;
    if (static_keys(false).count(key)) return true;
    if (scope == ssRange) return key == "layer_height";
    return scope == ssModel && static_keys(true).count(key);
}

// The settings in `config` that `scope` takes, as {key: value the way Orca writes it}.
json own_settings(const ModelConfig& config, SettingScope scope)
{
    json j = json::object();
    for (const std::string& key : config.keys())
        if (scope_takes(scope, key)) j[key] = config.opt_serialize(key);
    return j;
}

// Puts {key: value} on a model, a part, a modifier or a height range. What the scope doesn't take,
// what Orca doesn't know and values it can't read are left out. A modifier's filament is a slot
// number (from 1), kept within the `filaments` there are.
void set_own_settings(ModelConfig& config, const json& values, SettingScope scope, size_t filaments)
{
    if (!values.is_object()) return;
    for (auto& [key, value] : values.items()) {
        if (!value.is_string() || !scope_takes(scope, key)) continue;
        const std::string text = value.get<std::string>();
        if (key == "extruder") {
            const int slot = atoi(text.c_str());
            if (slot >= 1) config.set_key_value(key, new ConfigOptionInt(std::min(slot, (int)filaments)));
            continue;
        }
        if (!print_config_def.get(key)) continue;
        try {
            ConfigSubstitutionContext ctx(ForwardCompatibilitySubstitutionRule::Disable);
            config.set_deserialize(key, text, ctx);
        } catch (const std::exception& e) {
            LOGE("own setting %s: %s", key.c_str(), e.what());
        }
    }
}

// The settings of `from` that `scope` takes, onto `to`; what `to` already has stays.
void keep_own_settings(ModelConfig& to, const ModelConfig& from, SettingScope scope)
{
    for (const std::string& key : from.keys())
        if (scope_takes(scope, key) && !to.has(key))
            if (const ConfigOption* opt = from.option(key)) to.set_key_value(key, opt->clone());
}

// Which of a model's volumes that aren't printable parts come along, by their number in the order
// of the files (see merge_objects). `kept` comes back with the numbers of those that did, in the
// order they have in the model.
struct ExtraChoice {
    std::function<bool(size_t, const ModelVolume&)> take;   // none: all of them
    std::vector<size_t> kept;
};

// What a volume that isn't a printable part is to its model, in the app's words.
const char* extra_kind(const ModelVolume& v)
{
    if (v.is_modifier())         return "modifier";
    if (v.is_negative_volume())  return "negative";
    if (v.is_support_blocker())  return "blocker";
    if (v.is_support_enforcer()) return "enforcer";
    // the shapes that say where the seam goes
    switch (v.type()) {
    case ModelVolumeType::PRECISE_SEAM_LEFT:     return "seam_left";
    case ModelVolumeType::PRECISE_SEAM_RIGHT:    return "seam_right";
    case ModelVolumeType::PRECISE_SEAM_ENFORCED: return "seam_in";
    case ModelVolumeType::PRECISE_SEAM_BLOCKED:  return "seam_out";
    case ModelVolumeType::PRECISE_SEAM_NEUTRAL:  return "seam_plain";
    default:                                     return "seam";
    }
}

// The other way round: what the app calls a shape, as Orca's kind of volume.
ModelVolumeType volume_type(const std::string& kind)
{
    static const std::map<std::string, ModelVolumeType> types{
        {"part", ModelVolumeType::MODEL_PART}, {"negative", ModelVolumeType::NEGATIVE_VOLUME},
        {"blocker", ModelVolumeType::SUPPORT_BLOCKER}, {"enforcer", ModelVolumeType::SUPPORT_ENFORCER},
        {"seam", ModelVolumeType::PRECISE_SEAM_CENTER}, {"seam_left", ModelVolumeType::PRECISE_SEAM_LEFT},
        {"seam_right", ModelVolumeType::PRECISE_SEAM_RIGHT}, {"seam_in", ModelVolumeType::PRECISE_SEAM_ENFORCED},
        {"seam_out", ModelVolumeType::PRECISE_SEAM_BLOCKED}, {"seam_plain", ModelVolumeType::PRECISE_SEAM_NEUTRAL}};
    const auto it = types.find(kind);
    return it == types.end() ? ModelVolumeType::PARAMETER_MODIFIER : it->second;
}

// The body between a floor and a ceiling that have as many corners each, listed counter-clockwise as seen from
// above; a ceiling corner may sit on another one or on its floor corner, where the sides then close to an edge or a point.
TriangleMesh made_prism(const std::vector<Vec2f>& floor, const std::vector<Vec3f>& ceiling)
{
    indexed_triangle_set its;
    const int n = int(floor.size());
    std::map<std::array<float, 3>, int> at;
    auto put = [&](const Vec3f& p) { return at.try_emplace({p.x(), p.y(), p.z()}, int(at.size())).first->second; };
    std::vector<int> lo, hi;
    for (const Vec2f& p : floor)   lo.push_back(put(Vec3f(p.x(), p.y(), -0.5f)));
    for (const Vec3f& p : ceiling) hi.push_back(put(p));
    its.vertices.resize(at.size());
    for (const auto& [p, i] : at) its.vertices[i] = Vec3f(p[0], p[1], p[2]);
    auto face = [&](int a, int b, int c) { if (a != b && b != c && a != c) its.indices.emplace_back(a, b, c); };
    for (int i = 1; i + 1 < n; ++i) { face(lo[0], lo[i + 1], lo[i]); face(hi[0], hi[i], hi[i + 1]); }
    for (int i = 0; i < n; ++i) { const int j = (i + 1) % n; face(lo[i], lo[j], hi[j]); face(lo[i], hi[j], hi[i]); }
    return TriangleMesh(std::move(its));
}

// The form of a shape made in the app, one unit across and centred on its middle. The app draws the same forms
// (MadeShape in Mesh.kt): keep the two in step.
TriangleMesh made_form(const std::string& form)
{
    TriangleMesh mesh;
    if (form == "cylinder")    { mesh = make_cylinder(0.5, 1., 2. * PI / 120.); mesh.translate(0.f, 0.f, -0.5f); return mesh; }
    if (form == "cone")        { mesh = make_cone(0.5, 1., 2. * PI / 120.);     mesh.translate(0.f, 0.f, -0.5f); return mesh; }
    if (form == "sphere")        return make_sphere(0.5, 2. * PI / 72.);
    if (form == "hexagon") {   // one unit across its flats, which look along X
        std::vector<Vec2f> lo; std::vector<Vec3f> hi;
        for (int i = 0; i < 6; ++i) {
            const double a = PI / 6. + i * PI / 3., r = 0.5 / std::cos(PI / 6.);
            lo.emplace_back(float(r * std::cos(a)), float(r * std::sin(a)));
            hi.emplace_back(lo.back().x(), lo.back().y(), 0.5f);
        }
        return made_prism(lo, hi);
    }
    if (form == "wedge")         // full height along its left side, nothing along its right
        return made_prism({{-0.5f, -0.5f}, {0.5f, -0.5f}, {0.5f, 0.5f}, {-0.5f, 0.5f}},
                          {{-0.5f, -0.5f, 0.5f}, {0.5f, -0.5f, -0.5f}, {0.5f, 0.5f, -0.5f}, {-0.5f, 0.5f, 0.5f}});
    mesh = make_cube(1., 1., 1.); mesh.translate(-0.5f, -0.5f, -0.5f);
    return mesh;
}

// One ModelObject in `model` from objects read from files, centred on the origin. Every volume of
// every source object becomes a volume of it, placed as the file places it, so a model saved in
// several parts (or as several files drawn to fit together) keeps its parts: each can print with
// its own filament. Kept from the files: the shapes, their names, the filament number of each part
// and what was painted on them (colours, supports, seams, fuzzy skin); the volumes that aren't
// printed themselves (modifiers, negative parts, support blockers and enforcers, seam shapes), in
// the order of the files; and the settings the model, its parts, its modifiers and its height
// ranges have of their own. That is what the file says: what is sliced is what the request says
// (see add_plate_object), which starts out as this (see describe_object).
ModelObject* merge_objects(Model& model, const std::vector<const ModelObject*>& sources, const std::string& fallback_name, FileFacts* facts = nullptr,
                           ExtraChoice* extras = nullptr)
{
    ModelObject* mo = model.add_object();
    bool printable = false;
    size_t extra = 0, object = 0;
    for (const ModelObject* src : sources) {
        const size_t from = object++;
        if (mo->name.empty()) mo->name = src->name;
        int object_filament = 0;
        if (const ConfigOption* e = src->config.option("extruder")) object_filament = e->getInt();
        if (facts && facts->filament == 0) facts->filament = object_filament;
        // layer heights drawn on the desktop belong to that one model, from its foot to its top
        if (facts && sources.size() == 1) facts->layers = src->layer_height_profile.get();
        // several objects made one: a setting two of them have is the first one's, as when the desktop merges objects
        keep_own_settings(mo->config, src->config, ssModel);
        if (mo->layer_config_ranges.empty())
            for (const auto& [range, config] : src->layer_config_ranges)
                if (range.second > range.first) keep_own_settings(mo->layer_config_ranges[range], config, ssRange);
        const Transform3d it = src->instances.empty() ? Transform3d::Identity() : src->instances.front()->get_matrix();
        for (const ModelVolume* v : src->volumes) {
            if (v->mesh().its.indices.empty()) continue;
            if (!v->is_model_part()) {
                const size_t number = extra++;
                if (extras) {
                    if (extras->take && !extras->take(number, *v)) continue;
                    extras->kept.push_back(number);
                }
            }
            const Transform3d t = it * v->get_matrix();
            if (facts && !v->is_model_part()) facts->extras.emplace_back(t.linear(), from);
            const bool mirrored = t.linear().determinant() < 0;
            TriangleMesh m = v->mesh();
            m.transform(t, mirrored);
            ModelVolume* nv = mo->add_volume(std::move(m), v->type());
            nv->name = !v->name.empty() ? v->name : !src->name.empty() ? src->name : fallback_name;
            if (v->is_modifier()) {
                keep_own_settings(nv->config, v->config, ssModifier);
                continue;
            }
            if (!v->is_model_part()) continue;
            printable = true;
            keep_own_settings(nv->config, v->config, ssPart);
            int filament = object_filament;
            if (const ConfigOption* e = v->config.option("extruder")) if (e->getInt() > 0) filament = e->getInt();
            if (filament > 0) nv->config.set_key_value("extruder", new ConfigOptionInt(filament));
            // Painting is stored per triangle, in the order of the triangles; a mirrored placement
            // re-winds them, which the stored painting doesn't follow.
            if (!mirrored) {
                nv->mmu_segmentation_facets.assign(v->mmu_segmentation_facets);
                nv->supported_facets.assign(v->supported_facets);
                nv->seam_facets.assign(v->seam_facets);
                nv->fuzzy_skin_facets.assign(v->fuzzy_skin_facets);
            }
        }
    }
    if (!printable) {
        model.delete_object(mo);
        throw Slic3r::RuntimeError("Nothing printable in " + fallback_name);
    }
    if (mo->name.empty()) mo->name = fallback_name;
    mo->add_instance();
    if (facts) {
        facts->origin = mo->raw_mesh_bounding_box().center();
        ModelInstance* first = sources.size() == 1 && !sources[0]->instances.empty() ? sources[0]->instances.front() : nullptr;
        if (first && first->is_assemble_initialized()) {
            const Transform3d it = first->get_matrix(), as = first->get_assemble_transformation().get_matrix();
            const Transform3d t = as * it.inverse();
            if (t.matrix().allFinite() && std::abs(t.linear().determinant()) > 1e-9) {
                facts->assembled = true;
                facts->stance_as_placed = (as.matrix() - it.matrix()).cwiseAbs().maxCoeff() < 1e-3;
                facts->stance = t * Eigen::Translation3d(facts->origin);
            }
        }
    }
    mo->center_around_origin(false);
    return mo;
}

// A plate object from its files (STL, 3MF, OBJ, AMF…: whatever libslic3r reads). `pick` < 0 takes
// everything in them as one model; `pick` = k takes only the k-th object of the first file, for a
// file that holds several models. Files after the first are parts added to the model: always whole.
// A paint file among them (see write_paint) is what was painted on the model in the app.
ModelObject* load_merged(Model& model, const std::vector<std::string>& files, int pick, FileCache& cache, FileFacts* facts = nullptr,
                         ExtraChoice* extras = nullptr)
{
    const std::vector<std::string> paths = model_files(files);
    std::vector<const ModelObject*> sources;
    for (size_t f = 0; f < paths.size(); ++f) {
        int index = 0;
        for (const ModelObject* src : read_file(paths[f], cache).objects)
            if (f > 0 || pick < 0 || index++ == pick) {
                sources.push_back(src);
                if (facts) facts->file_of.push_back(f);
            }
    }
    if (sources.empty()) throw Slic3r::RuntimeError("No objects in " + (paths.empty() ? std::string("the file") : paths.front()));
    if (facts && pick >= 0) {
        const FilePlates& plates = file_plates(paths.front(), cache);
        if (pick < (int)plates.of.size()) facts->plate = plates.of[pick];
    }
    ModelObject* mo = merge_objects(model, sources, fs::path(paths.front()).stem().string(), facts, extras);
    for (const std::string& file : files)
        if (is_paint_file(file)) read_paint(*mo, file);
    return mo;
}

// The filament colours a 3MF project was saved with ("#RRGGBB" or "#RRGGBBAA"), in filament order;
// empty for anything else. They tell which colour each painted area and each part was meant to have.
std::vector<std::string> file_colours(const std::string& path)
{
    std::vector<std::string> colours;
    if (!boost::algorithm::iends_with(path, ".3mf")) return colours;
    mz_zip_archive zip;
    mz_zip_zero_struct(&zip);
    if (!open_zip_reader(&zip, path)) return colours;
    const int idx = mz_zip_reader_locate_file(&zip, "Metadata/project_settings.config", nullptr, 0);
    mz_zip_archive_file_stat st;
    if (idx >= 0 && mz_zip_reader_file_stat(&zip, idx, &st) && st.m_uncomp_size > 0 && st.m_uncomp_size < (16u << 20)) {
        std::string text((size_t)st.m_uncomp_size, '\0');
        if (mz_zip_reader_extract_to_mem(&zip, idx, text.data(), text.size(), 0)) {
            const json j = json::parse(text, nullptr, false);
            if (j.is_object() && j.contains("filament_colour") && j["filament_colour"].is_array())
                for (auto& c : j["filament_colour"])
                    if (c.is_string()) colours.push_back(c.get<std::string>());
        }
    }
    close_zip_reader(&zip);
    return colours;
}

// A shape made in the app, as one more volume of `mo`:
// {kind, form, m[9], at[3], use, name?, config?:{}, file?}. `form` is a "box", a "cylinder", a "cone" or
// a "hexagon" standing on its own Z, a "wedge" or a "sphere" (see made_form), one unit across and centred on its middle; `m` (row-major 3×3) takes that
// into the frame of the model's mesh (the one merge_objects leaves the model in) and `at` is where
// its middle goes there. So it turns and resizes with the model, like a volume of the model's file.
// `kind` says what it is to the model in the words of extra_kind: a "modifier" (with `config`, its
// settings), a "negative" part, a support "blocker" or "enforcer", or one of the seam shapes. The forms "art" (see
// artMesh) and "mesh" (brought in from a file) are the mesh in `file`, and the kind "part" is printed like a part of the model, with `config` as its settings.
// A raised drawing in its colours has `inks`:[{file, config?:{}}…], a solid of each colour in the frame of `file` and what
// it prints with on top of `config`: each becomes a volume of its own.
void add_made_shape(ModelObject& mo, const json& given, size_t filaments)
{
    json sh = given;
    if (sh.is_object() && sh.value("kind", std::string()) == "part" && sh.contains("inks") && sh["inks"].is_array() && !sh["inks"].empty()) {
        const json inks = sh["inks"];
        sh.erase("inks");
        // one that follows the surface has each colour bent as well, all in the frame of the bent whole
        json bent = json::array();
        if (sh.contains("skin") && sh["skin"].is_object() && sh["skin"].contains("inks") && sh["skin"]["inks"].is_array()) bent = sh["skin"]["inks"];
        if (bent.size() == inks.size()) { sh["m"] = sh["skin"]["m"]; sh["at"] = sh["skin"]["at"]; }
        sh.erase("skin");
        size_t n = 0;
        for (const json& ink : inks) {
            json one = sh;
            one["file"] = (bent.size() == inks.size() ? bent[n] : ink).at("file");
            one["name"] = sh.value("name", std::string()) + " " + std::to_string(++n);
            if (!one.contains("config") || !one["config"].is_object()) one["config"] = json::object();
            if (ink.contains("config")) one["config"].update(ink["config"]);
            add_made_shape(mo, one, filaments);
        }
        return;
    }
    // text that follows the surface (see wrapArt): its bent mesh instead of the flat one
    if (sh.is_object() && sh.contains("skin") && sh["skin"].is_object()) {
        sh["m"] = sh["skin"]["m"]; sh["at"] = sh["skin"]["at"];
        if (sh["skin"].contains("paths") && !sh["skin"]["paths"].empty()) sh["file"] = sh["skin"]["paths"][0];
    }
    if (!sh.is_object() || !sh.value("use", true)) return;
    if (!sh.contains("m") || !sh["m"].is_array() || sh["m"].size() != 9 || !sh.contains("at") || !sh["at"].is_array() || sh["at"].size() != 3) return;
    Transform3d t = Transform3d::Identity();
    for (int i = 0; i < 9; ++i) {
        if (!sh["m"][i].is_number()) return;
        t.linear()(i / 3, i % 3) = sh["m"][i].get<double>();
    }
    for (int i = 0; i < 3; ++i) {
        if (!sh["at"][i].is_number()) return;
        t.translation()(i) = sh["at"][i].get<double>();
    }
    // a shape squeezed flat has no inside: nothing it could change
    const double det = t.linear().determinant();
    if (!t.matrix().allFinite() || !(std::abs(det) > 1e-9)) return;
    const std::string form = sh.value("form", std::string("box")), kind = sh.value("kind", std::string("modifier"));
    TriangleMesh mesh;
    if (form == "art" || form == "mesh") {
        const std::string file = sh.value("file", std::string());
        if (!mesh.ReadSTLFile(file.c_str()) || mesh.empty()) throw Slic3r::RuntimeError("Couldn't read " + sh.value("name", std::string("a text or drawing")));
    }
    else mesh = made_form(form);
    // Its size goes into the mesh and its turn into the volume, as the desktop keeps a volume: opened from a 3MF it
    // still has axes of its own. One that is askew (its model was stretched after it was turned) is put down as it is.
    Matrix3d turn = t.linear();
    Vec3d size = turn.colwise().norm().transpose();
    if (det < 0.) size.x() = -size.x();
    for (int c = 0; c < 3; ++c) turn.col(c) /= size(c);
    const bool square = (turn.transpose() * turn).isApprox(Matrix3d::Identity(), 1e-5);
    if (square) {
        Transform3d scale = Transform3d::Identity();
        scale.linear() = size.asDiagonal();
        mesh.transform(scale, det < 0.);
    } else mesh.transform(t, det < 0.);
    ModelVolume* v = mo.add_volume(std::move(mesh), volume_type(kind));
    if (square) {   // add_volume puts the mesh about its middle and keeps where that was
        Transform3d put = Transform3d::Identity();
        put.linear() = turn;
        put.translation() = t.translation() + turn * v->get_offset();
        v->set_transformation(Geometry::Transformation(put));
    }
    v->name = sh.value("name", std::string());
    if ((v->is_modifier() || v->is_model_part()) && sh.contains("config")) set_own_settings(v->config, sh["config"], ssModifier, filaments);
}

// One plate object from its request entry:
// {path | paths[], object?, name, x, y, xf[9], filament, parts?:[slot…], paint?:[slot…],
//  stance?:{m[9], t[3]} (where it goes in the assembly view, from the frame of its mesh), config?:{}, partConfig?:[{}…], extras?:[{use, config?:{}}…], shapes?:[{…}…], ranges?:[{from, to, config?:{}}…]}.
// `object` picks one model out of a file that holds several (see load_merged).
// The instance is translate(x, y) · xf, then dropped onto the bed: the same transform the viewer shows.
// `filament` is the slot of the model (1-based); `parts` gives its printable parts their own, in file
// order (0 = the model's); `paint[k-1]` is the slot for what the file painted with its filament k
// (0 = not painted: those areas print like the rest of their part). Without `paint`, painting is dropped.
// What the model has of its own is what the request says, whatever its files say: `config` are the
// settings of the model, `partConfig` those of its printable parts in file order; `extras` says of
// each of its other volumes (modifiers, negative parts, support blockers and enforcers, seam shapes,
// in file order) whether it is used and, for a modifier, gives its settings; `ranges` are its height
// ranges, in mm up from the plate, with theirs. A request without `extras` takes those volumes along
// except the modifiers: what plates saved before the app knew of them got. An empty `extras` leaves all
// of them out: the app has made them shapes of its own, which are among `shapes` with those made in it
// (see add_made_shape). `layer_height` is what a height range
// that doesn't say prints with.
ModelObject* add_plate_object(Model& model, const json& o, size_t filaments, FileCache& cache, double layer_height = 0.2)
{
    const json none = json::array();
    auto list = [&](const char* key) -> const json& { return o.contains(key) && o[key].is_array() ? o[key] : none; };
    const bool chosen = o.contains("extras") && o["extras"].is_array();
    const json& extras = list("extras");
    ExtraChoice choice;
    choice.take = [&](size_t k, const ModelVolume& v) {
        if (chosen && extras.empty()) return false;
        if (!chosen || k >= extras.size() || !extras[k].is_object()) return !v.is_modifier();
        return extras[k].value("use", false);
    };
    ModelObject* mo = load_merged(model, sources_of(o), o.value("object", -1), cache, nullptr, &choice);
    if (o.contains("name")) mo->name = o["name"].get<std::string>();
    Transform3d t = Transform3d::Identity();
    t.linear() = read_xf(o);
    t.translation() = Vec3d(o.value("x", 0.0), o.value("y", 0.0), 0.0);
    mo->instances.front()->set_transformation(Geometry::Transformation(t));
    mo->ensure_on_bed();
    // where it goes in the assembly view: nothing that is printed, but a project saved from here has it
    if (o.contains("stance") && o["stance"].is_object()) {
        const json& st = o["stance"];
        Transform3d as = Transform3d::Identity();
        if (st.contains("m") && st["m"].is_array() && st["m"].size() == 9 && st.contains("t") && st["t"].is_array() && st["t"].size() == 3) {
            for (int i = 0; i < 9; ++i) as.linear()(i / 3, i % 3) = st["m"][i].get<double>();
            for (int i = 0; i < 3; ++i) as.translation()(i) = st["t"][i].get<double>();
            if (as.matrix().allFinite() && std::abs(as.linear().determinant()) > 1e-9) mo->instances.front()->set_assemble_from_transform(as);
        }
    }

    const int n = (int)filaments;
    const json& parts = list("parts");
    const json& names = list("names");   // what the app calls them: its own files say nothing
    const json& paint = list("paint");
    const json& part_config = list("partConfig");
    EnforcerBlockerStateMap states;
    bool any_paint = false;
    for (size_t k = 0; k < states.size(); ++k) {
        const int slot = k >= 1 && k <= paint.size() ? paint[k - 1].get<int>() : 0;
        states[k] = slot >= 1 && slot <= n && slot <= (int)EnforcerBlockerType::ExtruderMax ? EnforcerBlockerType(slot) : EnforcerBlockerType::NONE;
        any_paint |= states[k] != EnforcerBlockerType::NONE;
    }
    size_t part = 0, extra = 0;
    for (ModelVolume* v : mo->volumes) {
        // what the file put there is in the filament numbers and the settings of the project it was saved from
        v->config.reset();
        if (!v->is_model_part()) {
            const size_t k = extra < choice.kept.size() ? choice.kept[extra] : extras.size();
            ++extra;
            if (v->is_modifier() && k < extras.size() && extras[k].contains("config")) set_own_settings(v->config, extras[k]["config"], ssModifier, filaments);
            continue;
        }
        const int slot = part < parts.size() ? parts[part].get<int>() : 0;
        if (part < names.size() && names[part].is_string() && !names[part].get<std::string>().empty()) v->name = names[part].get<std::string>();
        if (part < part_config.size()) set_own_settings(v->config, part_config[part], ssPart, filaments);
        ++part;
        if (slot >= 1) v->config.set_key_value("extruder", new ConfigOptionInt(std::min(slot, n)));
        if (v->mmu_segmentation_facets.empty()) continue;
        const std::vector<bool>& used = v->mmu_segmentation_facets.get_data().used_states;
        bool keeps = false, changes = false;
        for (size_t k = 1; k < used.size() && k < states.size(); ++k)
            if (used[k]) {
                keeps   |= states[k] != EnforcerBlockerType::NONE;
                changes |= states[k] != EnforcerBlockerType(k);
            }
        if (!any_paint || !keeps) v->mmu_segmentation_facets.reset();
        else if (changes) v->mmu_segmentation_facets.remap_states(*v, states);
    }
    // The model stands on the bed by now: a shape that reaches below it, or beside it, moves nothing.
    for (const json& sh : list("shapes")) add_made_shape(*mo, sh, filaments);
    const int slot = std::clamp(o.value("filament", 1), 1, n);
    mo->config.reset();
    if (o.contains("config")) set_own_settings(mo->config, o["config"], ssModel, filaments);
    mo->config.set_key_value("extruder", new ConfigOptionInt(slot));

    // Height ranges. Orca reads the layer height of every range without looking whether it has one.
    mo->layer_config_ranges.clear();
    if (const ConfigOption* own = mo->config.option("layer_height")) layer_height = own->getFloat();
    for (const json& r : list("ranges")) {
        if (!r.is_object()) continue;
        const double from = std::max(0., r.value("from", 0.)), to = r.value("to", 0.);
        if (!(to > from + EPSILON)) continue;
        ModelConfig& config = mo->layer_config_ranges[{from, to}];
        if (r.contains("config")) set_own_settings(config, r["config"], ssRange, filaments);
        const ConfigOption* h = config.option("layer_height");
        if (!h || !(h->getFloat() > 0.)) config.set_key_value("layer_height", new ConfigOptionFloat(layer_height));
    }
    return mo;
}

// Layer heights drawn by hand, [z, height, z, height…] going up, made to fit the model as it stands now. It was drawn
// on the model at some height; one resized since then takes it along, stretched. Orca drops a profile without a word
// when it doesn't end at the very top of the model or start with the very height of the first layer, so both are
// written here and never taken from the drawing. Empty when there is nothing usable in it.
std::vector<double> hand_profile(const SlicingParameters& sp, const json& drawn)
{
    std::vector<double> in;
    if (drawn.is_array())
        for (size_t i = 0; i + 1 < drawn.size(); i += 2) {
            const double z = drawn[i].get<double>(), h = drawn[i + 1].get<double>();
            if (!std::isfinite(z) || !std::isfinite(h) || h <= 0. || z < 0. || (!in.empty() && z < in[in.size() - 2])) return {};
            in.push_back(z); in.push_back(h);
        }
    const double top = sp.object_print_z_uncompensated_height();
    if (in.size() < 4 || in[in.size() - 2] < EPSILON || top < EPSILON) return {};
    const double stretch = top / in[in.size() - 2];
    auto within = [&](double h) { return std::clamp(h, sp.min_layer_height, sp.max_layer_height); };

    const double first = sp.first_object_layer_height;
    const double from = sp.first_object_layer_height_fixed() ? std::min(first, top) : 0.;
    std::vector<double> out{0., first};
    if (from > 0.) { out.push_back(from); out.push_back(first); }
    // what the drawing says right above the first layer; at a step the upper side of it counts
    double above = in[1];
    for (size_t i = 0; i + 3 < in.size(); i += 2) {
        const double z1 = in[i] * stretch, z2 = in[i + 2] * stretch;
        if (z1 > from + EPSILON) break;
        above = z2 > z1 + EPSILON ? lerp(in[i + 1], in[i + 3], std::clamp((from - z1) / (z2 - z1), 0., 1.)) : in[i + 3];
    }
    if (from < top - EPSILON) { out.push_back(from); out.push_back(within(above)); }
    for (size_t i = 0; i < in.size(); i += 2) {
        const double z = in[i] * stretch;
        if (z <= from + EPSILON || z >= top - EPSILON) continue;
        out.push_back(z); out.push_back(within(in[i + 1]));
    }
    out.push_back(top); out.push_back(within(in.back()));
    return out;
}

// Variable layer height: drawn by hand ({byHand: true, hand: [z, height…]}), or from the recipe {quality 0..1, smooth,
// radius, keepMin}: the desktop's "Adaptive" and "Smooth" buttons, in that order.
std::vector<double> variable_profile(const DynamicPrintConfig& config, const ModelObject& mo, const Vec3d& shrink, const json& spec,
                                     SlicingParameters* params_out = nullptr)
{
    SlicingParameters sp = PrintObject::slicing_parameters(config, mo, 0.f, shrink);
    if (params_out) *params_out = sp;
    if (spec.value("byHand", false)) {
        std::vector<double> drawn = hand_profile(sp, spec.value("hand", json::array()));
        // nothing drawn yet: even layers, as a place to start drawing from
        return drawn.empty() ? layer_height_profile_from_ranges(sp, mo.layer_config_ranges) : drawn;
    }
    const float quality = std::clamp(spec.value("quality", 0.5f), 0.f, 1.f);
    std::vector<double> profile = layer_height_profile_adaptive(sp, mo, quality);
    if (spec.value("smooth", true)) {
        const unsigned radius = (unsigned)std::clamp(spec.value("radius", 5), 1, 10);
        profile = smooth_height_profile(profile, sp, HeightProfileSmoothingParams(radius, spec.value("keepMin", false)));
    }
    return profile;
}

// ---------------------------------------------------------------- painting on a model
// Orca's own painting engine (TriangleSelector), driven by a finger instead of a mouse. One model is
// painted at a time; it stays loaded between calls, with the paint of the kind being worked on
// unpacked into a selector per part.

class PaintSelector : public TriangleSelector {
public:
    explicit PaintSelector(const TriangleMesh& mesh) : TriangleSelector(mesh) {}

    // How many triangles the part is drawn with right now: painting splits them along the brush.
    size_t leaves() const
    {
        size_t n = 0;
        for (const Triangle& tr : m_triangles) if (tr.valid() && !tr.is_split()) ++n;
        return n;
    }

    // Those triangles as the viewer draws them: three corners of position, normal and colour number
    // (7 floats each). The colour number is the paint state; where nothing is painted it is `base`.
    float* write(float* out, const Transform3f& place, int base) const
    {
        for (const Triangle& tr : m_triangles) {
            if (!tr.valid() || tr.is_split()) continue;
            const Vec3f a = place * m_vertices[tr.verts_idxs[0]].v, b = place * m_vertices[tr.verts_idxs[1]].v, c = place * m_vertices[tr.verts_idxs[2]].v;
            Vec3f n = (b - a).cross(c - a);
            const float l = n.norm();
            if (l > 0.f) n /= l;
            const int state = int(tr.get_state());
            const float colour = float(state == 0 ? base : state);
            for (const Vec3f* at : {&a, &b, &c}) {
                *out++ = at->x(); *out++ = at->y(); *out++ = at->z();
                *out++ = n.x();   *out++ = n.y();   *out++ = n.z();
                *out++ = colour;
            }
        }
        return out;
    }

    // select_patch() cuts triangles along the edge of the brush until their sides are shorter than a
    // limit, which the desktop sets to 0.05 mm whenever the brush changes size. A phone draws and
    // slices the result too, and a finger is nowhere near that exact, so the limit here is coarser.
    // Telling the selector it has already seen this brush size keeps it from going back to its own.
    // `radius_sqr` is the cursor's own, `finest` the limit in mm, `unit` how long a millimetre of the
    // plate is where the selector measures (see plate_unit).
    void detail(float radius_sqr, float finest, float unit)
    {
        m_old_cursor_radius_sqr = radius_sqr;
        set_edge_limit(finest * unit);
    }

    // Orca's gap fill: areas of one colour smaller than `max_area` mm2 take the colour of what is around
    // them, here the neighbour they share the longest border with. An area whose neighbours are all as
    // small as itself waits for the next round. Says how many areas changed.
    int fill_gaps(const Transform3f& trafo, double max_area)
    {
        int filled = 0;
        for (int round = 0; round < 8; ++round) {
            const auto [neighbors, propagated] = precompute_all_neighbors();
            struct Patch { std::vector<int> facets; double area = 0.; std::map<int, double> border; };
            std::vector<Patch> patches;
            std::vector<int>   patch_of(m_triangles.size(), -1);
            for (size_t start = 0; start < m_triangles.size(); ++start) {
                if (patch_of[start] >= 0 || !m_triangles[start].valid() || m_triangles[start].is_split()) continue;
                const int id = int(patches.size());
                patches.emplace_back();
                Patch& patch = patches.back();
                const EnforcerBlockerType state = m_triangles[start].get_state();
                patch_of[start] = id;
                patch.facets.push_back(int(start));
                for (size_t at = 0; at < patch.facets.size(); ++at) {
                    const int f = patch.facets[at];
                    const std::array<int, 3> v = m_triangles[f].verts_idxs;
                    const Vec3f p[3] = {trafo * m_vertices[v[0]].v, trafo * m_vertices[v[1]].v, trafo * m_vertices[v[2]].v};
                    patch.area += 0.5 * double((p[1] - p[0]).cross(p[2] - p[0]).norm());
                    for (int side = 0; side < 3; ++side) {
                        std::vector<int> touching;
                        append_touching_subtriangles(neighbors[f](side), v[(side + 1) % 3], v[side], touching);
                        // a neighbour that is cut less finely lies along more than this side
                        if (touching.empty() && propagated[f](side) >= 0 && !m_triangles[propagated[f](side)].is_split())
                            touching.push_back(propagated[f](side));
                        const double shared = double((p[(side + 1) % 3] - p[side]).norm()) / double(std::max<size_t>(1, touching.size()));
                        for (int other : touching) {
                            if (m_triangles[other].get_state() != state) patch.border[other] += shared;
                            else if (patch_of[other] < 0) { patch_of[other] = id; patch.facets.push_back(other); }
                        }
                    }
                }
            }
            std::vector<std::pair<int, EnforcerBlockerType>> change;
            for (size_t i = 0; i < patches.size(); ++i) {
                if (patches[i].area >= max_area) continue;
                std::map<int, double> by_state;
                for (const auto& [facet, length] : patches[i].border)
                    if (patches[patch_of[facet]].area >= max_area) by_state[int(m_triangles[facet].get_state())] += length;
                if (by_state.empty()) continue;
                const auto most = std::max_element(by_state.begin(), by_state.end(), [](const auto& a, const auto& b) { return a.second < b.second; });
                change.emplace_back(int(i), EnforcerBlockerType(most->first));
            }
            if (change.empty()) break;
            for (const auto& [i, state] : change) for (int f : patches[i].facets) m_triangles[f].set_state(state);
            filled += int(change.size());
        }
        // nothing is selected, so this only joins again what no longer needs to be split
        if (filled > 0) { seed_fill_unselect_all_triangles(); seed_fill_apply_on_triangles(EnforcerBlockerType::NONE); }
        return filled;
    }
};

// Orca measures and cuts triangles in the part's own coordinates, unless it is stretched unevenly: then
// on the plate. How long one millimetre of the plate is there.
float plate_unit(const Transform3d& trafo)
{
    const Vec3d sf = Geometry::Transformation(trafo).get_scaling_factor();
    return is_approx(sf(0), sf(1)) && is_approx(sf(1), sf(2)) ? float(1. / sf(0)) : 1.f;
}

// The brush radius the way a cursor keeps it (TriangleSelector::Cursor's constructor).
float cursor_radius_sqr(const Transform3d& trafo, float radius_world)
{
    // written the way the cursor does it: the selector compares the two for being the same number
    const Vec3d sf = Geometry::Transformation(trafo).get_scaling_factor();
    if (is_approx(sf(0), sf(1)) && is_approx(sf(1), sf(2))) return float(Slic3r::sqr(radius_world / sf(0)));
    return Slic3r::sqr(radius_world);
}

struct PaintPart {
    ModelVolume*                   volume = nullptr;
    Transform3d                    to_part = Transform3d::Identity();   // the model's frame -> the part's own
    Transform3f                    place = Transform3f::Identity();     // and back, for drawing
    Transform3d                    trafo = Transform3d::Identity();     // the part on the plate: what the brush size is measured in
    Transform3d                    turn = Transform3d::Identity();      // the same without the move
    AABBTreeIndirect::Tree3f       tree;
    std::unique_ptr<PaintSelector> selector;                            // of the kind being painted
    int                            slot = 1;                            // the filament it prints with where no colour is painted
    bool                           touched = false;                     // by the stroke in progress
    TriangleSelector::ClippingPlane clip;                               // the model is looked into: what is beyond this is cut away
};

// A point of the surface under the finger, in the coordinates of the part it is on.
struct PaintHit {
    int   part  = -1;
    int   facet = -1;
    Vec3f at    = Vec3f::Zero();
    Vec3f eye   = Vec3f::Zero();   // where the ray came from
};

// What some parts looked like on the other side of a stroke, to go back (or forward again) to.
struct PaintStep {
    int kind = 0;
    std::vector<std::pair<int, TriangleSelector::TriangleSplittingData>> parts;
};

struct PaintSession {
    Model                  model;
    ModelObject*           object = nullptr;
    std::vector<PaintPart> parts;
    int                    kind = -1;
    std::vector<PaintStep> undo, redo;
    int                    steps = 0;       // strokes in effect; 0 = the model is as it was opened
    PaintHit               last, ahead;     // of the stroke in progress: the last point painted, and one too close to it to paint yet
    bool                   has_ahead = false;
    bool                   flat = false;    // the brush is a disc seen from the finger, not a ball
};

std::mutex                    g_paint_mutex;
std::unique_ptr<PaintSession> g_paint;

const size_t PAINT_UNDO_STEPS = 40;
enum PaintTool { ptBrush = 0, ptSmartFill = 1, ptBucketFill = 2 };

// The stroke in progress is over: its result goes onto the model, and what was there before is kept for undo.
void paint_close_step(PaintSession& s)
{
    PaintStep step;
    step.kind = s.kind;
    for (size_t i = 0; i < s.parts.size(); ++i) {
        PaintPart& p = s.parts[i];
        if (!p.touched || !p.selector) continue;
        p.touched = false;
        FacetsAnnotation& a = annotation(*p.volume, s.kind);
        TriangleSelector::TriangleSplittingData before = a.get_data();
        if (a.set(*p.selector)) step.parts.emplace_back(int(i), std::move(before));
    }
    s.last = PaintHit();
    s.has_ahead = false;
    if (step.parts.empty()) return;
    s.undo.push_back(std::move(step));
    if (s.undo.size() > PAINT_UNDO_STEPS) s.undo.erase(s.undo.begin());
    s.redo.clear();
    ++s.steps;
}

// Unpacks the paint of one kind for every part. Only one kind is unpacked at a time: a selector
// takes several times the memory of the mesh it sits on.
void paint_show(PaintSession& s, int kind)
{
    kind = std::clamp(kind, 0, pkCount - 1);
    if (s.kind == kind) return;
    paint_close_step(s);
    for (PaintPart& p : s.parts) {
        p.selector.reset();
        p.selector = std::make_unique<PaintSelector>(p.volume->mesh());
        const FacetsAnnotation& a = annotation(*p.volume, kind);
        if (!a.empty()) p.selector->deserialize(a.get_data(), false);
    }
    s.kind = kind;
}

PaintHit paint_cast(const PaintSession& s, const Vec3d& origin, const Vec3d& towards)
{
    PaintHit best;
    bool     inside = false;    // the ray meets the model from within: at the cut it is solid there
    if (towards.squaredNorm() < 1e-18) return best;
    const Vec3d dir = towards.normalized();
    double nearest = std::numeric_limits<double>::max();
    for (size_t i = 0; i < s.parts.size(); ++i) {
        const PaintPart& p = s.parts[i];
        const Vec3d o = p.to_part * origin, d = (p.to_part.linear() * dir).normalized();
        const indexed_triangle_set& its = p.volume->mesh().its;
        igl::Hit<float> hit;
        if (!p.clip.is_active()) {
            if (!AABBTreeIndirect::intersect_ray_first_hit(its.vertices, its.indices, p.tree, o, d, hit)) continue;
        } else {
            std::vector<igl::Hit<float>> hits;
            AABBTreeIndirect::intersect_ray_all_hits(its.vertices, its.indices, p.tree, o, d, hits);
            const auto first = std::find_if(hits.begin(), hits.end(), [&](const igl::Hit<float>& h) {
                return h.t >= 0.f && !p.clip.is_mesh_point_clipped((o + d * double(h.t)).cast<float>()); });
            if (first == hits.end()) continue;
            hit = *first;
        }
        const Vec3d at = o + d * double(hit.t);
        // how far along the ray, measured where all the parts share one frame
        const double along = (p.place.cast<double>() * at - origin).dot(dir);
        if (along >= nearest) continue;
        nearest = along;
        best.part = int(i); best.facet = hit.id; best.at = at.cast<float>(); best.eye = o.cast<float>();
        inside = p.clip.is_active() && its_face_normal(its, its.indices[hit.id]).cast<double>().dot(d) > 0.;
    }
    return inside ? PaintHit() : best;
}

// One mark of the brush: a ball at `to`, or the sausage from `from` to `to` when both are on one part.
// The flat brush is the same seen from the finger: a disc that goes straight through.
void paint_mark(PaintSession& s, const PaintHit& from, const PaintHit& to, EnforcerBlockerType state, float radius)
{
    PaintPart& p = s.parts[to.part];
    const auto shape = s.flat ? TriangleSelector::CursorType::CIRCLE : TriangleSelector::CursorType::SPHERE;
    const bool joined = from.part == to.part && (from.at - to.at).squaredNorm() > 1e-10f;
    std::unique_ptr<TriangleSelector::Cursor> cursor = joined
        ? TriangleSelector::DoublePointCursor::cursor_factory(from.at, to.at, to.eye, radius, shape, p.trafo, p.clip)
        : TriangleSelector::SinglePointCursor::cursor_factory(to.at, to.eye, radius, shape, p.trafo, p.clip);
    p.selector->detail(cursor_radius_sqr(p.trafo, radius), std::clamp(radius / 8.f, 0.1f, 0.25f), plate_unit(p.trafo));
    p.selector->select_patch(joined ? from.facet : to.facet, std::move(cursor), state, p.turn, true);
    p.touched = true;
}

void paint_flush_ahead(PaintSession& s, EnforcerBlockerType state, float radius)
{
    if (!s.has_ahead) return;
    s.has_ahead = false;
    paint_mark(s, s.last, s.ahead, state, radius);
    s.last = s.ahead;
}

// The finger moved along `rays` (origin and direction, six floats each, in the model's frame).
void paint_brush(PaintSession& s, const std::vector<float>& rays, EnforcerBlockerType state, float radius)
{
    for (size_t i = 0; i + 5 < rays.size(); i += 6) {
        const PaintHit hit = paint_cast(s, Vec3d(rays[i], rays[i + 1], rays[i + 2]), Vec3d(rays[i + 3], rays[i + 4], rays[i + 5]));
        if (hit.part < 0) {
            // off the model: the stroke picks up again where the finger comes back onto it
            paint_flush_ahead(s, state, radius);
            s.last = PaintHit();
        } else if (s.last.part != hit.part) {
            paint_flush_ahead(s, state, radius);
            paint_mark(s, PaintHit(), hit, state, radius);
            s.last = hit;
        } else if ((s.parts[hit.part].turn.linear() * (hit.at - s.last.at).cast<double>()).norm() < radius * 0.3) {
            // marks closer together than this change next to nothing: wait for the finger to get further
            s.ahead = hit;
            s.has_ahead = true;
        } else {
            s.has_ahead = false;
            paint_mark(s, s.last, hit, state, radius);
            s.last = hit;
        }
    }
    // what is on screen always reaches the finger
    paint_flush_ahead(s, state, radius);
}

// A tap with a fill tool: the area around the first point of `rays` that lands on the model.
void paint_fill(PaintSession& s, const std::vector<float>& rays, int tool, EnforcerBlockerType state, float angle)
{
    for (size_t i = 0; i + 5 < rays.size(); i += 6) {
        const PaintHit hit = paint_cast(s, Vec3d(rays[i], rays[i + 1], rays[i + 2]), Vec3d(rays[i + 3], rays[i + 4], rays[i + 5]));
        if (hit.part < 0) continue;
        PaintPart& p = s.parts[hit.part];
        // 90 degrees and up: no edge stops the fill
        if (tool == ptBucketFill) p.selector->bucket_fill_select_triangles(hit.at, hit.facet, p.clip, angle >= 89.5f ? -1.f : angle, true, true);
        else p.selector->seed_fill_select_triangles(hit.at, hit.facet, p.turn, p.clip, std::min(angle, 90.f), 0.f, Vec3f::UnitZ(), true);
        p.selector->seed_fill_apply_on_triangles(state);
        p.touched = true;
        return;
    }
}

// Every face that hangs over at less than `angle` degrees from level gets `state`, like the desktop's
// "Highlight overhang areas" + Enforce. Faces lying on the plate are left out: nothing goes under them.
void paint_overhangs(PaintSession& s, EnforcerBlockerType state, float angle)
{
    const double limit = std::cos(Geometry::deg2rad(double(std::clamp(angle, 1.f, 89.f))));
    for (PaintPart& p : s.parts) {
        const indexed_triangle_set& its = p.volume->mesh().its;
        const Matrix3d normals = p.turn.linear().inverse().transpose();
        for (size_t i = 0; i < its.indices.size(); ++i) {
            const auto& f = its.indices[i];
            const Vec3d a = p.trafo * its.vertices[f[0]].cast<double>(), b = p.trafo * its.vertices[f[1]].cast<double>(), c = p.trafo * its.vertices[f[2]].cast<double>();
            if (a.z() < 0.05 && b.z() < 0.05 && c.z() < 0.05) continue;
            const Vec3d n = (normals * its_face_normal(its, f).cast<double>()).normalized();
            if (-n.z() <= limit) continue;
            p.selector->set_facet(int(i), state);
            p.touched = true;
        }
    }
}

// Everything between two heights above the plate, all the way round and on every part.
void paint_height(PaintSession& s, EnforcerBlockerType state, float from, float to)
{
    if (to < from) std::swap(from, to);
    // a phone draws and slices every triangle along the two edges: big models get them a little coarser
    double around = 0.;
    for (const PaintPart& p : s.parts) around = std::max(around, p.volume->mesh().transformed_bounding_box(p.trafo).size().norm());
    const float finest = std::clamp(float(around) / 1000.f, 0.1f, 0.25f);
    for (PaintPart& p : s.parts) {
        const BoundingBoxf3 box = p.volume->mesh().transformed_bounding_box(p.trafo);
        if (box.max.z() < from || box.min.z() > to) continue;
        p.selector->detail(cursor_radius_sqr(p.trafo, 1.f), finest, plate_unit(p.trafo));
        p.selector->select_patch(0, TriangleSelector::SinglePointCursor::cursor_factory(from, Vec3f(0.f, 0.f, 1.f), to - from, p.trafo, p.clip), state, p.turn, true);
        p.touched = true;
    }
}

bool paint_step_back(PaintSession& s, std::vector<PaintStep>& from, std::vector<PaintStep>& to)
{
    paint_close_step(s);
    if (from.empty()) return false;
    PaintStep step = std::move(from.back());
    from.pop_back();
    paint_show(s, step.kind);
    PaintStep other;
    other.kind = step.kind;
    for (auto& [index, data] : step.parts) {
        PaintPart& p = s.parts[index];
        FacetsAnnotation& a = annotation(*p.volume, step.kind);
        other.parts.emplace_back(index, a.get_data());
        p.selector->deserialize(data, true);
        a.set_data(std::move(data));
    }
    to.push_back(std::move(other));
    return true;
}

bool paint_has(const PaintSession& s, int kind)
{
    for (const PaintPart& p : s.parts) if (!annotation(*p.volume, kind).empty()) return true;
    return false;
}

// The model as it looks now, written into `jbuf` (a direct buffer the viewer uploads from), and what
// the app shows around it. When the buffer is too small nothing is written and `need` says how many
// bytes it takes.
json paint_state(JNIEnv* env, PaintSession& s, jobject jbuf)
{
    size_t leaves = 0;
    for (const PaintPart& p : s.parts) if (p.selector) leaves += p.selector->leaves();
    json has = json::array();
    for (int kind = 0; kind < pkCount; ++kind) has.push_back(paint_has(s, kind));
    json info = {{"ok", true}, {"kind", s.kind}, {"triangles", leaves}, {"undo", s.undo.size()}, {"redo", s.redo.size()},
                 {"changed", s.steps != 0}, {"has", has}};
    const size_t need = leaves * 21 * sizeof(float);
    void* at = jbuf ? env->GetDirectBufferAddress(jbuf) : nullptr;
    const jlong room = jbuf ? env->GetDirectBufferCapacity(jbuf) : 0;
    if (!at || room < 0 || size_t(room) < need) {
        info["need"] = need;
        return info;
    }
    float* out = static_cast<float*>(at);
    for (const PaintPart& p : s.parts)
        if (p.selector) out = p.selector->write(out, p.place, s.kind == pkColour ? p.slot : 0);
    info["floats"] = leaves * 21;
    return info;
}

// ---------------------------------------------------------------- the user's own presets
// Orca keeps what a user saves or imports under <data dir>/user/default: one JSON per preset, holding
// what differs from the preset it is built on ("inherits"). The app reads and writes the same files
// with the same functions, so a preset can travel between the desktop and the phone, either way.

fs::path user_dir() { return fs::path(data_dir()) / PRESET_USER_DIR / DEFAULT_USER_FOLDER_NAME; }

const char* type_dir(const std::string& type)
{
    return type == "printer" ? PRESET_PRINTER_NAME : type == "filament" ? PRESET_FILAMENT_NAME : PRESET_PRINT_NAME;
}

// Which vendor's profiles hold one of Orca's presets, by type and name, read once from the vendor
// index files. It tells which vendor has to be loaded for a preset of the user's to find its parent.
const std::map<std::string, std::string>& vendor_index(const std::string& type)
{
    static std::map<std::string, std::map<std::string, std::string>> index;
    static bool built = false;
    if (!built) {
        built = true;
        struct List { const char* key; const char* type; };
        const List lists[] = {{"machine_list", "printer"}, {"filament_list", "filament"}, {"process_list", "print"}};
        try {
            for (auto& e : fs::directory_iterator(g_profiles)) {
                if (e.path().extension() != ".json" || !fs::is_directory(g_profiles / e.path().stem())) continue;
                std::ifstream in(e.path().string(), std::ios::binary);
                const json j = json::parse(in, nullptr, false);
                if (!j.is_object()) continue;
                for (const List& l : lists)
                    if (j.contains(l.key) && j[l.key].is_array())
                        for (auto& item : j[l.key])
                            if (item.is_object() && item.contains("name") && item["name"].is_string())
                                index[l.type].emplace(item["name"].get<std::string>(), e.path().stem().string());
            }
        } catch (const std::exception& e) {
            LOGE("vendor index: %s", e.what());
        }
    }
    return index[type];
}

// A preset file as far as the app has to know it before the engine gets it.
struct PresetFile {
    std::string type;       // "printer" | "filament" | "print", or empty when it is none of them
    std::string name, inherits;
    std::string entry;      // the name of the file it was read from
    std::string text;       // the JSON itself, kept for the presets of a file being brought in
    bool        version = false;
};

PresetFile read_preset_json(const json& j, const std::string& entry)
{
    PresetFile p;
    p.entry = entry;
    if (!j.is_object()) return p;
    auto text = [&](const char* key) { return j.contains(key) && j[key].is_string() ? j[key].get<std::string>() : std::string(); };
    p.name     = text(BBL_JSON_KEY_NAME);
    p.inherits = text(BBL_JSON_KEY_INHERITS);
    p.version  = Semver::parse(text(BBL_JSON_KEY_VERSION)).has_value();
    // the engine tells the three kinds apart by the one key each of them alone has
    p.type = j.contains("printer_settings_id") ? "printer" : j.contains("print_settings_id") ? "print" : j.contains("filament_settings_id") ? "filament" : "";
    return p;
}

bool is_preset_archive(const std::string& path)
{
    using boost::algorithm::iends_with;
    return iends_with(path, ".orca_printer") || iends_with(path, ".orca_filament") || iends_with(path, ".orca_bundle") || iends_with(path, ".zip");
}

// The presets in a file the desktop exported: one JSON, or an archive of them (the bundles are zips,
// with the presets in folders and a bundle_structure.json that lists them).
std::vector<PresetFile> scan_presets(const std::string& path)
{
    const size_t too_big = 8u << 20;
    std::vector<PresetFile> found;
    auto add = [&](std::string text, const std::string& entry) {
        PresetFile p = read_preset_json(json::parse(text, nullptr, false), entry);
        p.text = std::move(text);
        found.push_back(std::move(p));
    };
    if (is_json_file(path)) {
        boost::system::error_code ec;
        if (fs::file_size(path, ec) > too_big || ec) return found;
        std::ifstream in(path, std::ios::binary);
        add(std::string((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>()), fs::path(path).filename().string());
        return found;
    }
    if (!is_preset_archive(path)) return found;
    mz_zip_archive zip;
    mz_zip_zero_struct(&zip);
    if (!open_zip_reader(&zip, path)) return found;
    const mz_uint count = mz_zip_reader_get_num_files(&zip);
    for (mz_uint i = 0; i < count; ++i) {
        mz_zip_archive_file_stat st;
        if (!mz_zip_reader_file_stat(&zip, i, &st) || st.m_is_directory || st.m_uncomp_size == 0 || st.m_uncomp_size > too_big) continue;
        std::string name = st.m_filename;
        if (const size_t cut = name.find_last_of("/\\"); cut != std::string::npos) name = name.substr(cut + 1);
        if (!boost::algorithm::iends_with(name, ".json") || name == BUNDLE_STRUCTURE_JSON_NAME || name == PRESET_BUNDLE_METADATA) continue;
        std::string text((size_t)st.m_uncomp_size, '\0');
        if (!mz_zip_reader_extract_to_mem(&zip, i, text.data(), text.size(), 0)) continue;
        add(std::move(text), name);
    }
    close_zip_reader(&zip);
    return found;
}

// One of the user's presets as it is on disk.
struct OwnFile {
    PresetFile preset;
    fs::path   path;
    json       data;
};

// The user's presets of one type as they are on disk, whatever vendor is loaded.
std::vector<OwnFile> own_files(const std::string& type)
{
    std::vector<OwnFile> found;
    boost::system::error_code ec;
    for (const fs::path& dir : {user_dir() / type_dir(type), user_dir() / type_dir(type) / "base"}) {
        if (!fs::is_directory(dir, ec)) continue;
        for (fs::directory_iterator it(dir, ec), end; !ec && it != end; it.increment(ec)) {
            if (it->path().extension() != ".json") continue;
            std::ifstream in(it->path().string(), std::ios::binary);
            OwnFile f;
            f.path   = it->path();
            f.data   = json::parse(in, nullptr, false);
            f.preset = read_preset_json(f.data, f.path.filename().string());
            if (f.preset.name.empty()) f.preset.name = f.path.stem().string();
            f.preset.type = type;
            found.push_back(std::move(f));
        }
    }
    return found;
}

std::vector<PresetFile> own_preset_files(const std::string& type)
{
    std::vector<PresetFile> found;
    for (OwnFile& f : own_files(type)) found.push_back(std::move(f.preset));
    return found;
}

// Written beside the file and then put in its place, so a preset is never left half written.
void write_own_file(const fs::path& path, const json& data)
{
    const fs::path tmp = path.string() + ".tmp";
    {
        std::ofstream o(tmp.string(), std::ios::binary | std::ios::trunc);
        o << data.dump(4) << "\n";
        o.close();
        if (!o) { boost::system::error_code ec; fs::remove(tmp, ec); throw std::runtime_error("The preset couldn't be written. Is the phone's storage full?"); }
    }
    fs::rename(tmp, path);
}

fs::path info_file(fs::path preset) { return preset.replace_extension(".info"); }

// Puts `to` in the place of `from` in a value of a preset file: a name, or a list of names.
bool rename_in(json& data, const char* key, const std::string& from, const std::string& to)
{
    if (!data.is_object() || !data.contains(key)) return false;
    json& v = data[key];
    bool changed = false;
    if (v.is_string() && v.get<std::string>() == from) { v = to; changed = true; }
    if (v.is_array())
        for (json& x : v)
            if (x.is_string() && x.get<std::string>() == from) { x = to; changed = true; }
    return changed;
}

// What a preset file says about itself, as opposed to the settings it holds.
bool is_preset_label(const std::string& key)
{
    static const std::set<std::string> labels = {"name", "from", "type", "version", "inherits", "is_custom_defined", "instantiation", "setting_id", "base_id", "user_id",
        "updated_time", "filament_id", "print_settings_id", "filament_settings_id", "printer_settings_id", "compatible_printers", "compatible_prints",
        "compatible_printers_condition", "compatible_prints_condition", "print_extruder_id", "print_extruder_variant", "filament_extruder_variant",
        "printer_extruder_id", "printer_extruder_variant"};
    return labels.count(key) != 0;
}

// The vendor a preset of the user's hangs from: up through what it is built on, across the user's
// own files, to one of Orca's presets. Empty when it stands on its own, "?" when the chain breaks.
std::string vendor_of(const PresetFile& p, const std::vector<PresetFile>& all, int depth = 0)
{
    if (p.inherits.empty()) return {};
    const auto& index = vendor_index(p.type);
    if (auto it = index.find(p.inherits); it != index.end()) return it->second;
    if (depth < 8)
        for (const PresetFile& q : all)
            if (q.type == p.type && q.name == p.inherits && &q != &p) return vendor_of(q, all, depth + 1);
    return "?";
}

// ---------------------------------------------------------------- the settings a 3MF project was saved with
// A project of OrcaSlicer or Bambu Studio carries the whole configuration it was saved with
// (Metadata/project_settings.config): every value, the names of the presets it stood on, and the
// settings its author had changed on them ("different_settings_to_system": the process, then each
// filament, then the printer). The desktop loads all of it, printer included. A phone is set up
// for one printer, so here the printer stays and a plan says what carries over: for the process
// and for each filament, the nearest preset of the chosen printer, with the author's changes on
// top as edits. Printer settings and custom G-code are never taken from a project.

std::string short_name(const std::string& preset)
{
    const size_t at = preset.find(" @");
    return boost::algorithm::trim_copy(at == std::string::npos ? preset : preset.substr(0, at));
}

// One of the presets the lists of the chosen printer show.
bool pickable(const Preset* p) { return p && p->is_compatible && (is_own(*p) ? p->is_visible : listable(*p)); }

std::string text_of(const DynamicPrintConfig& c, const char* key)
{
    auto* o = c.option<ConfigOptionString>(key);
    return o ? o->value : std::string();
}

std::vector<std::string> texts_of(const DynamicPrintConfig& c, const char* key)
{
    auto* o = c.option<ConfigOptionStrings>(key);
    return o ? o->values : std::vector<std::string>();
}

// The configuration a project was saved with, read the way the desktop reads it (old names of
// settings are brought up to date on the way). False for a file without one. `listed` gets the
// lists of changed settings as the file has them: the reader drops from its own copy the names
// this version of Orca has no setting for.
bool read_project_config(const std::string& path, DynamicPrintConfig& cfg, std::vector<std::string>& listed)
{
    if (!boost::algorithm::iends_with(path, ".3mf")) return false;
    mz_zip_archive zip;
    mz_zip_zero_struct(&zip);
    if (!open_zip_reader(&zip, path)) return false;
    const fs::path tmp = fs::path(data_dir()) / "tmp" / "project_settings.json";
    boost::system::error_code ec;
    fs::create_directories(tmp.parent_path(), ec);
    bool got = false;
    const int idx = mz_zip_reader_locate_file(&zip, "Metadata/project_settings.config", nullptr, 0);
    mz_zip_archive_file_stat st;
    // "{}" is what a model saved without its settings carries
    if (idx >= 0 && mz_zip_reader_file_stat(&zip, idx, &st) && st.m_uncomp_size > 8 && st.m_uncomp_size < (16u << 20))
        got = mz_zip_reader_extract_to_file(&zip, idx, tmp.string().c_str(), 0);
    close_zip_reader(&zip);
    int ret = -1;
    if (got) {
        try {
            ConfigSubstitutionContext ctx(ForwardCompatibilitySubstitutionRule::EnableSilent);
            std::map<std::string, std::string> key_values;
            std::string reason;
            ret = cfg.load_from_json(tmp.string(), ctx, true, key_values, reason);
            if (ret != 0) LOGE("project settings: %s", reason.c_str());
            std::ifstream in(tmp.string(), std::ios::binary);
            const json j = json::parse(in, nullptr, false);
            if (j.is_object() && j.contains("different_settings_to_system") && j["different_settings_to_system"].is_array())
                for (auto& e : j["different_settings_to_system"]) listed.push_back(e.is_string() ? e.get<std::string>() : std::string());
        } catch (const std::exception& e) {
            LOGE("project settings: %s", e.what());
        }
    }
    fs::remove(tmp, ec);
    return ret == 0;
}

// Entry `col` of a setting that holds a list, as text.
std::string element_text(const ConfigOption& opt, size_t col)
{
    const auto* vec = static_cast<const ConfigOptionVectorBase*>(&opt);
    if (vec->size() == 0) return {};
    std::unique_ptr<ConfigOption> one(opt.clone());
    auto* v = static_cast<ConfigOptionVectorBase*>(one.get());
    v->resize(1);
    v->set_at(&opt, 0, std::min(col, vec->size() - 1));
    return one->serialize();
}

// A setting as the text an edit of the app carries (see apply_override): one value where every
// nozzle variant has the same, or where only the first counts; the whole list otherwise.
std::string edit_text(const ConfigOption& opt, bool first_only)
{
    if (!opt.is_vector() || opt.type() == coPoints || opt.type() == coStrings) return opt.serialize();
    const auto* vec = static_cast<const ConfigOptionVectorBase*>(&opt);
    if (vec->size() <= 1) return opt.serialize();
    if (!first_only) {
        const std::vector<std::string> all = vec->vserialize();
        if (std::any_of(all.begin(), all.end(), [&](const std::string& e) { return e != all.front(); })) return opt.serialize();
    }
    return element_text(opt, 0);
}

// What a project changed and the app leaves where it is: custom G-code, settings this version of
// Orca doesn't have, and everything about the printer.
struct ProjectLeft { int gcode = 0, unknown = 0, printer = 0; };

// Never taken from a project: G-code and scripts, so that a file from somewhere can't put commands
// into a print unseen, and what only ties a preset to its place among the others.
bool project_key_left(const std::string& key, bool listed, ProjectLeft& left)
{
    static const std::set<std::string> ties{
        "inherits", "print_settings_id", "filament_settings_id", "printer_settings_id", "compatible_printers",
        "compatible_printers_condition", "compatible_prints", "compatible_prints_condition", "print_extruder_id",
        "print_extruder_variant", "filament_extruder_variant", "filament_self_index", "notes", "filament_notes",
        "filename_format", "default_filament_colour"};
    if (ties.count(key)) return true;
    const ConfigOptionDef* def = print_config_def.get(key);
    if (!def) return true;
    const bool text = def->type == coString || def->type == coStrings;
    if (key == "post_process" || (text && (def->is_code || boost::algorithm::ends_with(key, "_gcode")))) {
        if (listed) ++left.gcode;
        return true;
    }
    return false;
}

// The settings a project lists as changed for one of its presets, under the names they have today.
// `unknown` counts those this version of Orca has no setting for.
std::set<std::string> project_changed(const std::string& list, int* unknown = nullptr)
{
    std::vector<std::string> keys;
    unescape_strings_cstyle(list, keys);
    std::set<std::string> changed;
    for (std::string key : keys) {
        if (key.empty()) continue;
        std::string value;
        try { PrintConfigDef::handle_legacy(key, value); } catch (const std::exception&) { key.clear(); }   // leaves the name empty when it knows none
        if (!key.empty() && print_config_def.get(key)) changed.insert(key);
        else if (unknown) ++*unknown;
    }
    return changed;
}

// The process to print a project with on the chosen printer, and the edits that go on top of it.
json plan_process(const DynamicPrintConfig& project, const std::string& base_name, const std::set<std::string>& changed,
                  const std::string& current, ProjectLeft& left)
{
    PresetCollection& prints = g_bundle->prints;
    const std::string name = text_of(project, "print_settings_id");
    double layer = 0;
    if (auto* o = project.option<ConfigOptionFloat>("layer_height")) layer = o->value;
    auto layer_of = [](const Preset& p) { auto* o = p.config.option<ConfigOptionFloat>("layer_height"); return o ? o->value : 0.; };

    const Preset* by_name = name.empty() ? nullptr : prints.find_preset(name, false, true);
    const Preset* by_base = base_name.empty() ? nullptr : prints.find_preset(base_name, false, true);
    const Preset* target  = pickable(by_name) ? by_name : pickable(by_base) ? by_base : nullptr;
    std::string kind = "same";
    if (!target) {
        // Nothing of that name here. A process of the user's own that is in use and has the
        // project's layer height stays: it is how they tuned this printer. Else the namesake for
        // this printer, else a process of the same layer height, else the one in use.
        const std::string want = short_name(name), want_base = short_name(base_name);
        int best = -1;
        for (const Preset& p : prints) {
            if (!pickable(&p)) continue;
            const std::string mine = short_name(p.name);
            const bool namesake = (!want.empty() && mine == want) || (!want_base.empty() && mine == want_base);
            const bool same_layer = layer > 0 && std::abs(layer_of(p) - layer) < 1e-4;
            const bool tuned = same_layer && p.name == current && is_own(p);
            const int score = (tuned ? 16 : 0) + (namesake ? 8 : 0) + (same_layer ? 4 : 0) + (p.name == current ? 2 : 0) + (p.is_system ? 1 : 0);
            if (score > best) { best = score; target = &p; kind = namesake ? "kin" : same_layer ? "near" : "none"; }
        }
    }
    json plan{{"name", name}, {"layer", layer}, {"kind", target ? kind : "none"}, {"preset", target ? target->name : current}, {"edits", json::object()}};
    if (!target) return plan;

    json& edits = plan["edits"];
    if (kind == "same") {
        // As the desktop does: what the project lists as changed comes from the project, the rest
        // from the preset it was built on as it is here, and that is laid over the preset found.
        const DynamicPrintConfig* base = by_base ? &by_base->config : target->is_system ? &target->config : nullptr;
        for (const std::string& key : Preset::print_options()) {
            const bool listed = changed.count(key) > 0;
            if (project_key_left(key, listed, left)) continue;
            const ConfigOption* want = !base || listed ? project.option(key) : base->option(key);
            const ConfigOption* have = target->config.option(key);
            if (!want || !have) continue;
            const std::string value = edit_text(*want, false);
            if (value != edit_text(*have, false)) edits[key] = value;
        }
    } else {
        const std::vector<std::string>& options = Preset::print_options();
        for (const std::string& key : changed) {
            if (std::find(options.begin(), options.end(), key) == options.end() || project_key_left(key, true, left)) continue;
            const ConfigOption* want = project.option(key);
            const ConfigOption* have = target->config.option(key);
            if (!want || !have) continue;
            const std::string value = edit_text(*want, true);
            if (value != edit_text(*have, true)) edits[key] = value;
        }
        // No process of the project's layer height for this printer: the height itself carries
        // over where the nozzle allows it.
        if (kind == "none" && layer > 0 && !edits.contains("layer_height") && std::abs(layer_of(*target) - layer) > 1e-4) {
            const DynamicPrintConfig& printer = g_bundle->printers.get_edited_preset().config;
            auto* lo = printer.option<ConfigOptionFloats>("min_layer_height");
            auto* hi = printer.option<ConfigOptionFloats>("max_layer_height");
            const bool fits = (!lo || lo->values.empty() || layer >= lo->values.front() - 1e-6) && (!hi || hi->values.empty() || hi->values.front() <= 0 || layer <= hi->values.front() + 1e-6);
            if (fits)
                if (const ConfigOption* o = project.option("layer_height")) edits["layer_height"] = o->serialize();
        }
    }
    return plan;
}

std::string material_of(const DynamicPrintConfig& c)
{
    auto* o = c.option<ConfigOptionStrings>("filament_type");
    return o && !o->values.empty() ? boost::algorithm::to_upper_copy(boost::algorithm::trim_copy(o->values.front())) : std::string();
}

// The preset for one filament of a project on the chosen printer, and the edits on top of it.
// `index` counts the project's filaments from 0; `self_index` tells which filament each column of
// a setting kept per nozzle variant belongs to.
json plan_filament(const DynamicPrintConfig& project, size_t index, size_t count, const std::string& name, const std::string& base_name,
                   const std::set<std::string>& changed, const std::string& current, const std::vector<int>& self_index, ProjectLeft& left)
{
    PresetCollection& fils = g_bundle->filaments;
    const std::vector<std::string> types = texts_of(project, "filament_type");
    const std::string material = index < types.size() ? boost::algorithm::to_upper_copy(boost::algorithm::trim_copy(types[index])) : std::string();
    // the project's value of a setting for this filament
    auto mine = [&](const ConfigOption& opt) {
        if (!opt.is_vector()) return opt.serialize();
        const size_t size = static_cast<const ConfigOptionVectorBase*>(&opt)->size();
        size_t col = index < size ? index : 0;
        if (size == self_index.size() && size > count)
            for (size_t c = 0; c < size; ++c)
                if (self_index[c] == int(index) + 1) { col = c; break; }
        return element_text(opt, col);
    };
    auto first = [](const ConfigOption& opt) { return opt.is_vector() ? element_text(opt, 0) : opt.serialize(); };

    const Preset* by_name = name.empty() ? nullptr : fils.find_preset(name, false, true);
    const Preset* by_base = base_name.empty() ? nullptr : fils.find_preset(base_name, false, true);
    const Preset* in_use  = fils.find_preset(current, false, true);
    const Preset* target  = pickable(by_name) ? by_name : pickable(by_base) ? by_base : nullptr;
    std::string kind = "same";
    const bool loaded = pickable(in_use);
    const std::string want = short_name(name), want_base = short_name(base_name);
    auto namesake = [&](const Preset& p) {
        const std::string mine = short_name(p.name);
        return (!want.empty() && mine == want) || (!want_base.empty() && mine == want_base);
    };
    // the same filament as Orca has it for this printer, when that is what the slot holds
    if (!target && loaded && namesake(*in_use)) { target = in_use; kind = "kin"; }
    // The slot holds the same material of another make: that spool is the user's and stays, with
    // its own values. The author's changes were made for theirs.
    if (!target && loaded && !material.empty() && material_of(in_use->config) == material) { target = in_use; kind = "near"; }
    // another material: the project's filament as Orca has it for this printer, else Orca's
    // generic preset for the material
    if (!target)
        for (const Preset& p : fils)
            if (pickable(&p) && namesake(p)) { target = &p; kind = "kin"; break; }
    if (!target && !material.empty()) {
        int best = -1;
        for (const Preset& p : fils) {
            if (!pickable(&p) || material_of(p.config) != material) continue;
            const int score = (short_name(p.name) == "Generic " + material ? 4 : 0) + (boost::algorithm::icontains(p.name, "Generic") ? 2 : 0) + (p.is_system ? 1 : 0);
            if (score > best) { best = score; target = &p; kind = "near"; }
        }
    }
    if (!target) { kind = "none"; target = in_use; }
    const std::vector<std::string> colours = texts_of(project, "filament_colour");
    json plan{{"file", index + 1}, {"name", name}, {"type", index < types.size() ? types[index] : std::string()},
              {"colour", index < colours.size() ? colours[index] : std::string()}, {"kind", kind},
              {"preset", target ? target->name : current}, {"edits", json::object()}};
    if (!target || kind == "near" || kind == "none") return plan;   // another make of the material: its own values stand

    json& edits = plan["edits"];
    const DynamicPrintConfig* base = kind != "same" ? nullptr : by_base ? &by_base->config : target->is_system ? &target->config : nullptr;
    for (const std::string& key : Preset::filament_options()) {
        const bool listed = changed.count(key) > 0;
        if (kind == "kin" && !listed) continue;
        if (project_key_left(key, listed, left)) continue;
        const ConfigOption* from_project = project.option(key);
        const ConfigOption* from_base    = base ? base->option(key) : nullptr;
        const ConfigOption* have         = target->config.option(key);
        if (!have) continue;
        std::string value;
        if (kind == "same" && base && !listed) { if (!from_base) continue; value = first(*from_base); }
        else { if (!from_project) continue; value = mine(*from_project); }
        if (value != first(*have)) edits[key] = value;
    }
    return plan;
}

// ---------------------------------------------------------------- the plate's picture

// The picture of the plate that the desktop puts at the head of a G-code file, where the printer's
// screen and its web page look for it (the sizes and the format are the printer profile's
// `thumbnails`). The desktop renders it with OpenGL. Here the same view is drawn by a small
// rasterizer, so it needs no surface and comes out the same on every phone: Orca's default view
// (from the front left, 45 degrees up, no perspective), its two lights, each part in the colour
// of its filament and what is painted in the colour it is painted with, on a clear background.
struct PictureMesh {
    const indexed_triangle_set* its = nullptr;   // a part's own mesh, or
    indexed_triangle_set        own;             // the triangles painted in one colour
    Transform3d                 world = Transform3d::Identity();
    Rgba                        colour;
    const indexed_triangle_set& triangles() const { return its ? *its : own; }
};

// The models of `model` from number `from` up to (not including) `to`, as what a picture is drawn of.
std::vector<PictureMesh> picture_meshes(const Model& model, const std::vector<Rgba>& colours, size_t from = 0, size_t to = size_t(-1))
{
    std::vector<PictureMesh> out;
    auto colour_of = [&](int filament) {
        Rgba c = colours.empty() ? Rgba{} : colours[filament >= 1 && size_t(filament) <= colours.size() ? size_t(filament - 1) : 0];
        // black gives the shading nothing to work with: lifted to dark grey, as the desktop does
        if (c.r < 51 && c.g < 51 && c.b < 51) c.r = c.g = c.b = 51;
        return c;
    };
    for (size_t number = from; number < to && number < model.objects.size(); ++number) {
        const ModelObject* mo = model.objects[number];
        if (mo->instances.empty()) continue;
        const Transform3d instance = mo->instances.front()->get_matrix();
        for (const ModelVolume* mv : mo->volumes) {
            if (!mv->is_model_part()) continue;
            const int filament = mv->extruder_id();
            PictureMesh piece;
            piece.world = instance * mv->get_matrix();
            if (mv->mmu_segmentation_facets.empty()) {
                piece.its = &mv->mesh().its;
                piece.colour = colour_of(filament);
                out.push_back(std::move(piece));
                continue;
            }
            // painted: state 0 is what was left alone, state k what prints with filament k
            std::vector<indexed_triangle_set> by_state;
            mv->mmu_segmentation_facets.get_facets(*mv, by_state);
            for (size_t state = 0; state < by_state.size(); ++state) {
                if (by_state[state].indices.empty()) continue;
                PictureMesh part = piece;
                part.own = std::move(by_state[state]);
                part.colour = colour_of(state == 0 ? filament : int(state));
                out.push_back(std::move(part));
            }
        }
    }
    return out;
}

// One picture, `w` by `h`: RGBA, rows from the bottom up (what Orca's writers take).
ThumbnailData draw_picture(const std::vector<PictureMesh>& meshes, unsigned w, unsigned h)
{
    ThumbnailData data;
    if (w == 0 || h == 0 || w > 4096 || h > 4096) return data;
    data.set(w, h);
    std::fill(data.pixels.begin(), data.pixels.end(), (unsigned char)0);

    Transform3d view = Transform3d::Identity();
    view.linear() = (Eigen::AngleAxisd(-PI / 4, Vec3d::UnitX()) * Eigen::AngleAxisd(PI / 4, Vec3d::UnitZ())).toRotationMatrix();
    Vec3d lo = Vec3d::Constant(std::numeric_limits<double>::max()), hi = Vec3d::Constant(std::numeric_limits<double>::lowest());
    for (const PictureMesh& m : meshes) {
        const Transform3d t = view * m.world;
        for (const stl_vertex& v : m.triangles().vertices) {
            const Vec3d e = t * v.cast<double>();
            lo = lo.cwiseMin(e); hi = hi.cwiseMax(e);
        }
    }
    if (lo.x() > hi.x()) return data;

    // drawn several times the size and averaged down, which smooths the edges
    const int ss = w * h <= 160u * 160u ? 4 : w * h <= 640u * 640u ? 3 : w * h <= 1500u * 1500u ? 2 : 1;
    const int W = int(w) * ss, H = int(h) * ss;
    const double scale = 0.92 * std::min(W / std::max(hi.x() - lo.x(), 1e-6), H / std::max(hi.y() - lo.y(), 1e-6));
    const double ox = W / 2. - (lo.x() + hi.x()) / 2. * scale, oy = H / 2. - (lo.y() + hi.y()) / 2. * scale;
    const float nothing = std::numeric_limits<float>::lowest();
    std::vector<float>         depth(size_t(W) * H, nothing);
    std::vector<unsigned char> rgb(size_t(W) * H * 3);

    // Orca's lights (shaders/gouraud_light.vs), in the viewer's frame
    static const Vec3f top(-0.4574957f, 0.4574957f, 0.7624929f), front(0.6985074f, 0.1397015f, 0.6985074f);
    std::vector<Vec3f> pts;
    for (const PictureMesh& m : meshes) {
        const Transform3d t = view * m.world;
        const indexed_triangle_set& its = m.triangles();
        pts.resize(its.vertices.size());
        for (size_t i = 0; i < pts.size(); ++i) {
            const Vec3d e = t * its.vertices[i].cast<double>();
            pts[i] = Vec3f(float(e.x() * scale + ox), float(e.y() * scale + oy), float(e.z()));
        }
        for (const stl_triangle_vertex_indices& f : its.indices) {
            const Vec3f &a = pts[f[0]], &b = pts[f[1]], &c = pts[f[2]];
            const float area = (b.x() - a.x()) * (c.y() - a.y()) - (b.y() - a.y()) * (c.x() - a.x());
            if (std::abs(area) < 1e-9f) continue;   // seen edge on
            const int x0 = std::max(0, int(std::floor(std::min({a.x(), b.x(), c.x()})))), x1 = std::min(W - 1, int(std::ceil(std::max({a.x(), b.x(), c.x()}))));
            const int y0 = std::max(0, int(std::floor(std::min({a.y(), b.y(), c.y()})))), y1 = std::min(H - 1, int(std::ceil(std::max({a.y(), b.y(), c.y()}))));
            if (x0 > x1 || y0 > y1) continue;
            // the face's normal: x and y are in pixels here, z still in mm
            Vec3f n = (b - a).cross(c - a);
            n = Vec3f(n.x() * float(scale), n.y() * float(scale), n.z());
            const float len = n.norm();
            if (len <= 0.f) continue;
            n /= len;
            if (n.z() < 0.f) n = -n;   // the side that is seen is the one that is lit
            const float light = 0.4f + std::max(n.dot(top), 0.f) * 0.48f + std::max(n.dot(front), 0.f) * 0.18f;
            const float shine = 0.075f * std::pow(std::max(2.f * n.dot(top) * n.z() - top.z(), 0.f), 20.f);
            auto lit = [&](unsigned char ch) { return (unsigned char)std::lround(std::clamp(shine + ch / 255.f * light, 0.f, 1.f) * 255.f); };
            const unsigned char r = lit(m.colour.r), g = lit(m.colour.g), bl = lit(m.colour.b);
            const float inv = 1.f / area;
            for (int y = y0; y <= y1; ++y) {
                const float py = y + 0.5f;
                for (int x = x0; x <= x1; ++x) {
                    const float px = x + 0.5f;
                    const float wa = ((b.x() - px) * (c.y() - py) - (b.y() - py) * (c.x() - px)) * inv;
                    const float wb = ((c.x() - px) * (a.y() - py) - (c.y() - py) * (a.x() - px)) * inv;
                    const float wc = 1.f - wa - wb;
                    if (wa < 0.f || wb < 0.f || wc < 0.f) continue;
                    const float z = wa * a.z() + wb * b.z() + wc * c.z();
                    const size_t at = size_t(y) * W + x;
                    if (z <= depth[at]) continue;
                    depth[at] = z;
                    rgb[at * 3] = r; rgb[at * 3 + 1] = g; rgb[at * 3 + 2] = bl;
                }
            }
        }
    }

    for (unsigned y = 0; y < h; ++y)
        for (unsigned x = 0; x < w; ++x) {
            unsigned sum[3] = {0, 0, 0}, covered = 0;
            for (int sy = 0; sy < ss; ++sy)
                for (int sx = 0; sx < ss; ++sx) {
                    const size_t at = size_t(y * ss + sy) * W + (x * ss + sx);
                    if (depth[at] == nothing) continue;
                    ++covered;
                    for (int k = 0; k < 3; ++k) sum[k] += rgb[at * 3 + k];
                }
            if (covered == 0) continue;
            unsigned char* px = &data.pixels[(size_t(y) * w + x) * 4];
            for (int k = 0; k < 3; ++k) px[k] = (unsigned char)(sum[k] / covered);
            px[3] = (unsigned char)(255u * covered / unsigned(ss * ss));
        }
    return data;
}

// ---------------------------------------------------------------- the spools a printer holds

// A printer that keeps its spools in a box (a Creality CFS, a Happy Hare unit, AFC lanes) says
// what material is in each place, in its own words. Orca's word for it:
std::string spool_material(std::string type)
{
    boost::algorithm::trim(type);
    boost::algorithm::to_upper(type);
    static const std::map<std::string, std::string> same = {
        {"PLA+", "PLA"}, {"PLA PRO", "PLA"}, {"PLA MATTE", "PLA"}, {"PLA-MATTE", "PLA"}, {"PLA SILK", "PLA"}, {"PLA-SILK", "PLA"},
        {"PLA HIGH SPEED", "PLA"}, {"PLA-HS", "PLA"}, {"PLA HS", "PLA"}, {"HYPER PLA", "PLA"}, {"ABS+", "ABS"}, {"PETG+", "PETG"},
        {"PET", "PETG"}, {"PETG HF", "PETG"}, {"PETG-HF", "PETG"}, {"NYLON", "PA"}, {"PPA", "PPA-CF"}};
    auto it = same.find(type);
    return it == same.end() ? type : it->second;
}

// The preset for a material among those the lists of the chosen printer show: Orca's generic one
// before a brand's, the one made for this printer model before one for all, and the user's own
// copy of it before Orca's. Null when nothing there prints the material.
const Preset* preset_for_material(const std::string& material)
{
    if (material.empty() || !g_bundle) return nullptr;
    // the model without its maker's name, as filament presets made for it carry it: "K1 Max_CFS-C"
    std::string model = printer_model_of(g_bundle->printers.get_selected_preset());
    if (const size_t space = model.find(' '); space != std::string::npos) model = model.substr(space + 1);
    const Preset* pick = nullptr;
    int best = -1;
    for (const Preset& p : g_bundle->filaments) {
        if (!pickable(&p) || material_of(p.config) != material) continue;
        const int score = (boost::algorithm::iequals(short_name(p.name), "Generic " + material) ? 8 : 0) +
                          (!model.empty() && boost::algorithm::icontains(p.name, model) ? 4 : 0) +
                          (boost::algorithm::icontains(p.name, "Generic") ? 2 : 0) + (is_own(p) ? 1 : 0);
        if (score > best) { best = score; pick = &p; }
    }
    return pick;
}

} // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*)
{
    g_vm = vm;
    return JNI_VERSION_1_6;
}

#define FN(name) extern "C" JNIEXPORT jstring JNICALL Java_app_orcamobile_core_OrcaCore_##name

FN(init)(JNIEnv* env, jobject, jstring resources, jstring data)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        fs::path res = jstr(env, resources), dat = jstr(env, data);
        set_resources_dir(res.string());
        set_data_dir(dat.string());
        // what reading and writing files left behind in the scratch folder goes when the engine starts
        boost::system::error_code gone;
        fs::remove_all(dat / "tmp", gone);
        fs::create_directories(dat / "tmp");
        set_temporary_dir((dat / "tmp").string());
        g_profiles = res / "profiles";
        boost::log::core::get()->set_filter(boost::log::trivial::severity >= boost::log::trivial::warning);
        return out(env, json{{"ok", true}, {"version", SoftFever_VERSION}});
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

FN(vendors)(JNIEnv* env, jobject)
{
    json a = json::array();
    try {
        std::set<std::string> names;
        for (auto& e : fs::directory_iterator(g_profiles)) {
            if (e.path().extension() != ".json") continue;
            std::string n = e.path().stem().string();
            if (n == PresetBundle::ORCA_FILAMENT_LIBRARY || n == "blacklist" || !fs::is_directory(g_profiles / n)) continue;
            names.insert(n);
        }
        for (auto& n : names) a.push_back(n);
    } catch (const std::exception& e) { LOGE("vendors: %s", e.what()); }
    return out(env, a);
}

FN(printerModels)(JNIEnv* env, jobject, jstring jvendor)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        std::string vendor = jstr(env, jvendor);
        json a = json::array();
        // no brand: the picker was closed, and what it was looking at can go
        if (vendor.empty()) { drop_browse(); return out(env, a); }
        PresetBundle& bundle = browse_vendor(vendor);
        auto vit = bundle.vendors.find(vendor);
        if (vit == bundle.vendors.end()) return out(env, a);
        for (const auto& m : vit->second.models) {
            json nozzles = json::array(), presets = json::array();
            for (const auto& v : m.variants) nozzles.push_back(v.name);
            for (const Preset& p : bundle.printers)
                if (listable(p) && printer_model_of(p) == m.id) presets.push_back(p.name);
            if (presets.empty()) continue;
            a.push_back({{"model", m.id}, {"name", m.name.empty() ? m.id : m.name}, {"family", m.family}, {"nozzles", nozzles}, {"presets", presets}});
        }
        return out(env, a);
    } catch (const std::exception& e) {
        return out(env, json::array());
    }
}

FN(selectPrinter)(JNIEnv* env, jobject, jstring jvendor, jstring jpreset)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        std::string vendor = jstr(env, jvendor), name = jstr(env, jpreset);
        ensure_vendor(vendor);
        if (!select_exact(g_bundle->printers, name))
            return out(env, err("Printer profile not found: " + name));
        g_bundle->update_compatible(PresetSelectCompatibleType::Always);
        const Preset& printer = g_bundle->printers.get_selected_preset();
        json own_fil, own_proc;
        const json fil = compatible_names(g_bundle->filaments, own_fil), proc = compatible_names(g_bundle->prints, own_proc);
        std::string def_fil, def_proc;
        if (auto* o = printer.config.option<ConfigOptionStrings>("default_filament_profile"); o && !o->values.empty()) def_fil = o->values.front();
        if (auto* o = printer.config.option<ConfigOptionString>("default_print_profile")) def_proc = o->value;
        auto contains = [](const json& a, const std::string& s) { for (auto& x : a) if (x == s) return true; return false; };
        // failing the printer's own choice, the first of Orca's presets (the user's own come before them)
        auto first = [](const json& a, const json& own) { return a.empty() ? std::string() : a[own.size() < a.size() ? own.size() : 0].get<std::string>(); };
        if (!contains(fil, def_fil)) {
            // The profile names a filament its own lists don't show (Orca's K1 printers with a CFS
            // do): the same material among those they do show, as the desktop picks it, and PLA
            // when the name says nothing. Never just the first of the list, which is ABS.
            const Preset* named = def_fil.empty() ? nullptr : g_bundle->filaments.find_preset(def_fil, false, true);
            const Preset* same = preset_for_material(named ? material_of(named->config) : std::string("PLA"));
            def_fil = same ? same->name : first(fil, own_fil);
        }
        if (!contains(proc, def_proc)) def_proc = first(proc, own_proc);
        // Same default the desktop sidebar applies when the printer changes.
        BedType bed_type = g_bundle->printers.get_edited_preset().get_default_bed_type(g_bundle.get());
        g_bundle->project_config.option<ConfigOptionEnum<BedType>>("curr_bed_type", true)->value = bed_type;
        const bool multi_bed = is_bbl(printer.config) || (printer.config.has("support_multi_bed_types") && printer.config.opt_bool("support_multi_bed_types"));
        std::string host_type = printer.config.has("host_type") ? printer.config.opt_serialize("host_type") : "";
        const bool shared_nozzle = !printer.config.has("single_extruder_multi_material") || printer.config.opt_bool("single_extruder_multi_material");
        return out(env, json{{"ok", true}, {"name", printer.name}, {"bed", bed_of(printer.config)}, {"filaments", fil}, {"processes", proc},
                             {"ownFilaments", own_fil}, {"ownProcesses", own_proc}, {"own", is_own(printer)}, {"parent", printer.inherits()},
                             {"defaultFilament", def_fil}, {"defaultProcess", def_proc}, {"model", printer_model_of(printer)},
                             {"bedType", g_bundle->project_config.opt_serialize("curr_bed_type")}, {"multiBed", multi_bed},
                             {"hostType", host_type}, {"bbl", is_bbl(printer.config)},
                             {"nozzles", std::max(1, g_bundle->get_printer_extruder_count())}, {"sharedNozzle", shared_nozzle}});
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

FN(presetOptions)(JNIEnv* env, jobject, jstring jtype, jstring jname)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        if (!g_bundle) return out(env, json::object());
        const Preset* p = collection(jstr(env, jtype)).find_preset(jstr(env, jname), false, true);
        if (!p) return out(env, json::object());
        json o = json::object();
        for (const std::string& k : p->config.keys()) {
            if (k == "inherits" || k == "compatible_printers" || k == "compatible_prints" || k == "compatible_printers_condition" || k == "compatible_prints_condition") continue;
            o[k] = p->config.opt_serialize(k);
        }
        return out(env, o);
    } catch (const std::exception& e) {
        return out(env, json::object());
    }
}

FN(optionDefs)(JNIEnv* env, jobject, jstring jkeys)
{
    json o = json::object();
    try {
        json keys = json::parse(jstr(env, jkeys));
        for (auto& k : keys) {
            const ConfigOptionDef* d = print_config_def.get(k.get<std::string>());
            if (!d) continue;
            json e{{"label", d->label}, {"full_label", d->full_label}, {"category", d->category}, {"tooltip", d->tooltip},
                   {"type", type_name(d->type)}, {"sidetext", d->sidetext}, {"mode", (int)d->mode}, {"multiline", d->multiline || d->is_code},
                   {"readonly", d->readonly}};
            if (!d->enum_values.empty()) { e["enum_values"] = d->enum_values; e["enum_labels"] = d->enum_labels; }
            if (d->min > -FLT_MAX) e["min"] = d->min;
            if (d->max < FLT_MAX) e["max"] = d->max;
            o[k.get<std::string>()] = e;
        }
    } catch (const std::exception& e) { LOGE("optionDefs: %s", e.what()); }
    return out(env, o);
}

// The user's own printers, whatever vendor is loaded, each with the vendor its parent belongs to:
// [{name, label, parent, vendor, bundle}]. A printer made from scratch has no vendor.
FN(userPrinters)(JNIEnv* env, jobject)
{
    json a = json::array();
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        const std::vector<PresetFile> all = own_preset_files("printer");
        for (const PresetFile& p : all) {
            const std::string vendor = vendor_of(p, all);
            if (vendor == "?") continue;   // built on a preset this Orca doesn't have: it can't be loaded
            a.push_back({{"name", p.name}, {"parent", p.inherits}, {"vendor", vendor}});
        }
    } catch (const std::exception& e) { LOGE("userPrinters: %s", e.what()); }
    return out(env, a);
}

// All of the user's presets, whatever printer is chosen: [{type, name, parent, vendor, known, printers, settings, changed}].
// `known` is false when what it is built on isn't there, so that it can't be used; `printers` are those it was made for,
// when it names them; `settings` is how many it holds; `changed` when its file was last written (seconds).
FN(ownPresets)(JNIEnv* env, jobject)
{
    json a = json::array();
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        for (const char* type : {"printer", "filament", "print"}) {
            const std::vector<OwnFile> files = own_files(type);
            std::vector<PresetFile> all;
            for (const OwnFile& f : files) all.push_back(f.preset);
            for (const OwnFile& f : files) {
                const std::string vendor = vendor_of(f.preset, all);
                json printers = json::array();
                int settings = 0;
                if (f.data.is_object()) {
                    if (auto it = f.data.find("compatible_printers"); it != f.data.end() && it->is_array())
                        for (const json& x : *it) if (x.is_string()) printers.push_back(x);
                    for (auto it = f.data.begin(); it != f.data.end(); ++it) settings += !is_preset_label(it.key());
                }
                boost::system::error_code ec;
                const std::time_t changed = fs::last_write_time(f.path, ec);
                a.push_back({{"type", type}, {"name", f.preset.name}, {"parent", f.preset.inherits}, {"vendor", vendor == "?" ? "" : vendor}, {"known", vendor != "?"},
                             {"printers", printers}, {"settings", settings}, {"changed", ec ? 0 : (long long)changed}});
            }
        }
    } catch (const std::exception& e) { LOGE("ownPresets: %s", e.what()); }
    return out(env, a);
}

// The settings one of the user's presets holds, as its file has them: {ok, settings:{key: value}}. A setting with a
// value for each extruder or variant has them all in one text when they differ.
FN(ownPreset)(JNIEnv* env, jobject, jstring jtype, jstring jname)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        const std::string name = jstr(env, jname);
        for (const OwnFile& f : own_files(jstr(env, jtype))) {
            if (f.preset.name != name || !f.data.is_object()) continue;
            json settings = json::object();
            for (auto it = f.data.begin(); it != f.data.end(); ++it) {
                if (is_preset_label(it.key())) continue;
                std::vector<std::string> values;
                if (it->is_string()) values.push_back(it->get<std::string>());
                else if (it->is_array()) { for (const json& x : *it) values.push_back(x.is_string() ? x.get<std::string>() : x.dump()); }
                else values.push_back(it->dump());
                if (std::adjacent_find(values.begin(), values.end(), std::not_equal_to<>()) == values.end() && values.size() > 1) values.resize(1);
                settings[it.key()] = boost::algorithm::join(values, ", ");
            }
            return out(env, json{{"ok", true}, {"settings", settings}});
        }
        return out(env, err("That preset is gone already."));
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

// Why one of the user's presets can't be called `name`, or nothing when it can.
std::string bad_preset_name(const std::string& name)
{
    if (name.empty()) return "Give the preset a name.";
    if (name.size() > 120) return "That name is too long.";
    if (name.find_first_of("<>[]:/\\|?*\"") != std::string::npos) return "A name can't have any of these in it: < > [ ] : / \\ | ? * \"";
    return {};
}

// Gives one of the user's presets another name, whatever printer is chosen. The desktop has no such thing (there it is
// saved under the new name and the old one deleted), so it is done on the files: the preset's own, and those of the
// user's presets that name it, be it as what they are built on or as the printer, process or filament they go with.
// The presets are read again afterwards; the app selects its printer anew. Returns {ok, name, also}: `also` is how many
// other presets were brought along.
FN(renamePreset)(JNIEnv* env, jobject, jstring jtype, jstring jname, jstring jto)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        const std::string type = jstr(env, jtype), name = jstr(env, jname);
        std::string to = jstr(env, jto);
        boost::algorithm::trim(to);
        if (const std::string bad = bad_preset_name(to); !bad.empty()) return out(env, err(bad));
        if (to == name) return out(env, json{{"ok", true}, {"name", to}, {"also", 0}});
        if (vendor_index(type).count(to)) return out(env, err("\"" + to + "\" is one of Orca's own presets. Choose another name."));
        std::vector<OwnFile> files = own_files(type);
        OwnFile* mine = nullptr;
        for (OwnFile& f : files) {
            if (f.preset.name == to) return out(env, err("You have a preset with this name."));
            if (f.preset.name == name) mine = &f;
        }
        if (!mine || !mine->data.is_object()) return out(env, err("That preset is gone already."));
        const fs::path target = mine->path.parent_path() / (to + ".json");
        if (fs::exists(target)) return out(env, err("You have a preset with this name."));

        mine->data["name"] = to;
        const char* id = type == "printer" ? "printer_settings_id" : type == "filament" ? "filament_settings_id" : "print_settings_id";
        if (type == "filament") {
            json& ids = mine->data[id];
            if (ids.is_array() && !ids.empty()) ids[0] = to; else ids = json::array({to});
        } else mine->data[id] = to;
        // the new file is there before the old one goes: were the app closed in between, there would be two, not none
        write_own_file(target, mine->data);
        boost::system::error_code ec;
        if (fs::exists(info_file(mine->path), ec)) fs::rename(info_file(mine->path), info_file(target), ec);
        fs::remove(mine->path, ec);

        int also = 0;
        for (const char* other : {"printer", "filament", "print"})
            for (OwnFile& f : own_files(other)) {
                bool changed = type == other && f.preset.name != to && rename_in(f.data, "inherits", name, to);
                if (type == "printer" && std::string(other) != "printer") changed |= rename_in(f.data, "compatible_printers", name, to);
                if (type == "print") {
                    if (std::string(other) == "filament") changed |= rename_in(f.data, "compatible_prints", name, to);
                    if (std::string(other) == "printer") changed |= rename_in(f.data, "default_print_profile", name, to);
                }
                if (type == "filament" && std::string(other) == "printer") changed |= rename_in(f.data, "default_filament_profile", name, to);
                if (!changed) continue;
                write_own_file(f.path, f.data);
                ++also;
            }

        // what is loaded still has the old name; one set of profiles is let go before the next is read, they are big
        drop_browse();
        const std::string vendor = g_vendor;
        g_bundle.reset();
        g_vendor.clear();
        if (!vendor.empty()) ensure_vendor(vendor);
        return out(env, json{{"ok", true}, {"name", to}, {"also", also}});
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

// Saves a preset with the user's edits as one of their own: {type, base, name, overrides:{}}.
// With `name` = `base` (a preset of the user's) the edits go into that preset; any other name makes
// a new one built on what `base` is built on, or replaces the user's preset of that name.
FN(savePreset)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        drop_browse();   // the user's presets are about to change: a brand loaded for the picker would be out of date
        if (!g_bundle) return out(env, err("Pick a printer first"));
        const json req = json::parse(jstr(env, jreq));
        const std::string type = req.at("type"), base = req.at("base");
        std::string name = req.at("name");
        boost::algorithm::trim(name);
        if (const std::string bad = bad_preset_name(name); !bad.empty()) return out(env, err(bad));
        PresetCollection& c = collection(type);
        if (const Preset* taken = c.find_preset(name, false, true); taken && !taken->can_overwrite())
            return out(env, err("\"" + name + "\" is one of Orca's own presets. Choose another name."));
        if (!select_exact(c, base)) return out(env, err("The preset \"" + base + "\" is gone."));
        if (req.contains("overrides"))
            for (auto& [k, v] : req["overrides"].items()) apply_override(c.get_edited_preset().config, k, v.get<std::string>());
        g_bundle->update_user_presets_directory(DEFAULT_USER_FOLDER_NAME);
        c.save_current_preset(name);
        const Preset& saved = c.get_selected_preset();
        boost::system::error_code ec;
        if (saved.name != name || !fs::exists(saved.file, ec)) return out(env, err("The preset couldn't be saved."));
        g_bundle->update_compatible(PresetSelectCompatibleType::Never);
        return out(env, json{{"ok", true}, {"name", saved.name}, {"parent", saved.inherits()}});
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

// Takes one of the user's presets out of a collection and off the disk. The collection must not be
// left pointing at a preset that is gone, nor at the wrong one once the list has moved up: when the
// preset is the selected one, `fallback` is selected first (or the first preset there is).
bool remove_preset(PresetCollection& c, const std::string& name, const std::string& fallback)
{
    std::string selected = c.get_selected_preset_name();
    if (selected == name) {
        c.select_preset_by_name(fallback, true);
        selected = c.get_selected_preset_name();
        if (selected == name) return false;
    }
    if (!c.delete_preset(name, true)) return false;
    c.select_preset_by_name(selected, true);
    return true;
}

// Deletes one of the user's presets (saved here or imported). With a printer made from scratch go the
// filaments and processes made for it alone, as on the desktop: nothing else could ever show them.
// Returns {ok, parent, also}: what it was built on, and how many presets went with it.
FN(deletePreset)(JNIEnv* env, jobject, jstring jtype, jstring jname)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        drop_browse();   // the user's presets are about to change: a brand loaded for the picker would be out of date
        if (!g_bundle) return out(env, err("Pick a printer first"));
        const std::string type = jstr(env, jtype), name = jstr(env, jname);
        PresetCollection& c = collection(type);
        const Preset* p = c.find_preset(name, false, true);
        if (!p || p->name != name) {
            // made for a brand that isn't the one loaded, or built on something that is gone: its files are all there is
            const std::vector<OwnFile> files = own_files(type);
            const auto mine = std::find_if(files.begin(), files.end(), [&](const OwnFile& f) { return f.preset.name == name; });
            if (mine == files.end()) return out(env, err("That preset is gone already."));
            for (const OwnFile& f : files)
                if (f.preset.name != name && f.preset.inherits == name)
                    return out(env, err("\"" + f.preset.name + "\" is built on this preset. Delete that one first."));
            boost::system::error_code ec;
            fs::remove(info_file(mine->path), ec);
            if (!fs::remove(mine->path, ec)) return out(env, err("The preset couldn't be deleted."));
            return out(env, json{{"ok", true}, {"parent", mine->preset.inherits}, {"also", 0}});
        }
        if (!is_own(*p)) return out(env, err("Orca's own presets can't be deleted."));
        const std::string parent = p->inherits();
        for (const Preset& q : c)
            if (is_own(q) && q.name != name && q.inherits() == name)
                return out(env, err("\"" + q.name + "\" is built on this preset. Delete that one first."));
        if (!remove_preset(c, name, parent)) return out(env, err("The preset couldn't be deleted."));
        int also = 0;
        if (&c == &g_bundle->printers && parent.empty())
            for (PresetCollection* other : {&g_bundle->filaments, &g_bundle->prints}) {
                std::vector<std::string> its;
                for (const Preset& q : *other) {
                    const auto* suits = q.config.option<ConfigOptionStrings>("compatible_printers");
                    if (is_own(q) && suits && suits->values.size() == 1 && suits->values.front() == name) its.push_back(q.name);
                }
                for (const std::string& n : its) also += remove_preset(*other, n, "");
            }
        g_bundle->update_compatible(PresetSelectCompatibleType::Never);
        return out(env, json{{"ok", true}, {"parent", parent}, {"also", also}});
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

// Copies the file of one of the user's presets to `out`, as the desktop's "Import configs" takes it.
FN(exportPreset)(JNIEnv* env, jobject, jstring jtype, jstring jname, jstring jout)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        const std::string name = jstr(env, jname);
        for (const OwnFile& f : own_files(jstr(env, jtype))) {
            if (f.preset.name != name) continue;
            fs::copy_file(f.path, jstr(env, jout), fs::copy_options::overwrite_existing);
            return out(env, json{{"ok", true}});
        }
        return out(env, err("Only presets of your own can be shared."));
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

// Brings in presets exported from the desktop: {files:[path…]}, each a preset JSON or an archive of
// them (.orca_printer, .orca_filament, .orca_bundle, .zip).
// Orca's own importer reads each preset, but the app hands them to it one by one rather than as the
// archive they came in, for three reasons. A preset only loads next to the preset it is built on,
// and only one vendor's profiles are loaded at a time, so each goes in with the vendor it hangs from
// loaded (without that, Orca would quietly rebuild a "Generic" filament on its library's or leave
// the preset out). A parent has to be in before what is built on it, whatever the order in the
// archive. And the desktop keeps a bundle's presets in a folder of their own, read-only and under a
// new id each time it comes in: on a phone they are more use as plain presets, which can be edited
// and are replaced when the same file is brought in again.
// Returns {ok, imported:[{type, name, parent, vendor}], skipped:[{label, reason}]}; `vendor` is
// empty for a preset that loads with any.
FN(importPresets)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        drop_browse();   // the user's presets are about to change: a brand loaded for the picker would be out of date
        const json req = json::parse(jstr(env, jreq));
        const std::string home = g_vendor;
        if (!g_bundle) ensure_vendor(PresetBundle::ORCA_FILAMENT_LIBRARY);
        json imported = json::array(), skipped = json::array();

        // What the files hold. A preset that is there twice is taken once: the desktop's zips repeat
        // a filament under every printer it suits.
        std::vector<PresetFile> good;
        std::set<std::pair<std::string, std::string>> seen;
        for (auto& f : req.at("files")) {
            const std::string path = f.get<std::string>();
            const std::string file_label = fs::path(path).filename().string();
            const size_t skipped_before = skipped.size();
            bool any = false;
            for (PresetFile& p : scan_presets(path)) {
                if (p.type.empty() || p.name.empty() || !p.version) {
                    skipped.push_back({{"label", p.name.empty() ? p.entry : p.name}, {"reason", "It isn't a printer, filament or process preset of OrcaSlicer."}});
                    continue;
                }
                any = true;
                if (seen.insert({p.type, p.name}).second) good.push_back(std::move(p));
            }
            if (any) continue;
            // an archive of something else (models, most likely) is said once, not file by file
            if (is_preset_archive(path)) {
                skipped.erase(skipped.begin() + skipped_before, skipped.end());
                skipped.push_back({{"label", file_label}, {"reason", boost::algorithm::iends_with(path, ".zip")
                    ? "There are no OrcaSlicer presets in it. Models packed in a zip have to be unpacked first."
                    : "There are no OrcaSlicer presets in it."}});
            } else if (skipped.size() == skipped_before)
                skipped.push_back({{"label", file_label}, {"reason", "It isn't a preset file of OrcaSlicer."}});
        }

        // Parents first.
        std::vector<const PresetFile*> order;
        {
            std::vector<bool> placed(good.size(), false);
            auto waits = [&](size_t i) {
                for (size_t k = 0; k < good.size(); ++k)
                    if (k != i && !placed[k] && good[k].type == good[i].type && good[k].name == good[i].inherits) return true;
                return false;
            };
            // the last round takes what is left: presets built on each other in a circle, which the importer will refuse
            for (size_t round = 0; round <= good.size() && order.size() < good.size(); ++round)
                for (size_t i = 0; i < good.size(); ++i)
                    if (!placed[i] && (round == good.size() || !waits(i))) { placed[i] = true; order.push_back(&good[i]); }
        }

        // The vendor each one needs: the one whose preset it is built on, be it through other presets
        // of this import or through presets the user has already.
        std::vector<PresetFile> known = good;
        for (PresetFile& p : known) p.text.clear();
        for (const char* type : {"printer", "filament", "print"})
            for (PresetFile& p : own_preset_files(type)) known.push_back(std::move(p));
        struct Group { std::string vendor; std::vector<const PresetFile*> presets; };
        std::vector<Group> groups;
        for (const PresetFile* p : order) {
            // Orca builds a preset on one of its own or on one made from scratch, never on one that is built on
            // another in turn: its importer would take such a preset, and it would be missing at the next start.
            if (!p->inherits.empty() && !vendor_index(p->type).count(p->inherits)) {
                const auto parent = std::find_if(known.begin(), known.end(), [&](const PresetFile& q) { return q.type == p->type && q.name == p->inherits; });
                if (parent != known.end() && !parent->inherits.empty()) {
                    skipped.push_back({{"label", p->name}, {"reason", "It is built on \"" + p->inherits + "\", which is built on another preset in turn. Orca can't keep presets stacked like that."}});
                    continue;
                }
            }
            std::string vendor = vendor_of(*p, known);
            // built on nothing or on Orca's filament library: any vendor does. Built on a preset nobody
            // knows: the importer may still know it under a newer name, with whatever is loaded.
            if (vendor == "?" || vendor == PresetBundle::ORCA_FILAMENT_LIBRARY) vendor.clear();
            auto it = std::find_if(groups.begin(), groups.end(), [&](const Group& g) { return g.vendor == vendor; });
            if (it == groups.end()) it = groups.insert(groups.end(), Group{vendor, {}});
            it->presets.push_back(p);
        }
        // with what is loaded first: mostly nothing else has to be
        std::stable_sort(groups.begin(), groups.end(), [&](const Group& a, const Group& b) {
            auto rank = [&](const Group& g) { return g.vendor.empty() ? 0 : g.vendor == home ? 1 : 2; };
            return rank(a) < rank(b);
        });

        boost::system::error_code ec;
        const fs::path stage = fs::path(data_dir()) / "tmp" / "preset-import";
        fs::remove_all(stage, ec);
        fs::create_directories(stage, ec);
        size_t serial = 0;
        for (const Group& g : groups) {
            if (!g.vendor.empty() && g.vendor != g_vendor) {
                try {
                    ensure_vendor(g.vendor);
                } catch (const std::exception& e) {
                    LOGE("import: %s", e.what());
                    for (const PresetFile* p : g.presets) skipped.push_back({{"label", p->name}, {"reason", "The profiles it is built on couldn't be loaded."}});
                    continue;
                }
            }
            std::vector<std::string> files;
            std::map<const PresetFile*, std::string> staged;
            for (const PresetFile* p : g.presets) {
                const std::string file = (stage / (std::to_string(serial++) + ".json")).string();
                std::ofstream(file, std::ios::binary) << p->text;
                files.push_back(file);
                staged[p] = file;
            }
            try {
                AppConfig app_config;
                // a preset of the user's with the same name is replaced: bringing it in again is how it is updated
                g_bundle->import_presets(files, [](const std::string&) { return 1; }, ForwardCompatibilitySubstitutionRule::EnableSilent, app_config);
            } catch (const std::exception& e) {
                LOGE("import: %s", e.what());
                files.clear();
            }
            const std::set<std::string> done(files.begin(), files.end());   // the importer leaves the files it took
            for (const PresetFile* p : g.presets) {
                PresetCollection& c = collection(p->type);
                const Preset* got = c.find_preset(p->name, false, true);
                if (done.count(staged[p]) && got && got->name == p->name && is_own(*got)) {
                    imported.push_back({{"type", p->type}, {"name", got->name}, {"parent", got->inherits()}, {"vendor", g.vendor}});
                    continue;
                }
                std::string reason = "Orca couldn't read it.";
                if (got && !is_own(*got)) reason = "One of Orca's own presets has this name already.";
                else if (!p->inherits.empty() && !c.find_preset2(p->inherits, true))
                    reason = "It is built on \"" + p->inherits + "\", a preset this version of Orca doesn't have.";
                skipped.push_back({{"label", p->name}, {"reason", reason}});
            }
        }
        fs::remove_all(stage, ec);
        if (!home.empty() && g_vendor != home) ensure_vendor(home);
        return out(env, json{{"ok", true}, {"imported", imported}, {"skipped", skipped}});
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

// What the settings of a 3MF project come to on the printer in use.
// Request: {path, printer, process, filaments:[{file, preset}…]}: the project, the printer and the
// process in use, and for each filament of the project that the plate needs (`file`, from 1) the
// preset its slot has now.
// Answer: {ok, has:false} for a file without settings, else {ok, has:true,
//   printer, model, sameModel, nozzle, ownNozzle, bedType: what it was saved for, and whether that is this printer's model,
//   process:{name, layer, kind, preset, edits:{key: value…}},
//   filaments:[{file, name, type, colour, kind, preset, edits}…],
//   left:{gcode, unknown, printer}: changes of the author's that stay behind: custom G-code,
//   settings this Orca doesn't have, and the printer settings it had changed that are otherwise
//   on the printer in use}.
// `kind` says how near `preset` comes: "same" = the project's own preset or the one it was built on,
// "kin" = its namesake for this printer, "near" = the closest there is (same layer height, same
// material), "none" = nothing nearer than what is in use.
FN(projectPlan)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        const json req = json::parse(jstr(env, jreq));
        DynamicPrintConfig project;
        std::vector<std::string> listed;
        if (!read_project_config(req.at("path").get<std::string>(), project, listed)) return out(env, json{{"ok", true}, {"has", false}});
        std::lock_guard<std::mutex> lk(g_mutex);
        if (!g_bundle) return out(env, err("Pick a printer first"));
        const std::string printer = req.at("printer");
        if (!select_exact(g_bundle->printers, printer)) return out(env, err("The printer preset \"" + printer + "\" is gone. Choose the printer again."));
        g_bundle->update_compatible(PresetSelectCompatibleType::Never);

        const size_t count = std::max(texts_of(project, "filament_colour").size(), texts_of(project, "filament_settings_id").size());
        // the lists below hold the process first, then the filaments, then the printer
        std::vector<std::string> bases = texts_of(project, "inherits_group"), lists = texts_of(project, "different_settings_to_system");
        bases.resize(count + 2);
        lists.resize(count + 2);
        std::vector<int> self_index;
        if (auto* o = project.option<ConfigOptionInts>("filament_self_index")) self_index = o->values;
        const std::vector<std::string> names = texts_of(project, "filament_settings_id");

        listed.resize(count + 2);
        ProjectLeft left;
        const std::set<std::string> process_changed = project_changed(lists[0]);
        project_changed(listed[0], &left.unknown);
        json answer{{"ok", true}, {"has", true}, {"printer", text_of(project, "printer_settings_id")}, {"model", text_of(project, "printer_model")}};
        answer["process"] = plan_process(project, bases[0], process_changed, req.value("process", std::string()), left);
        answer["filaments"] = json::array();
        if (req.contains("filaments"))
            for (auto& f : req["filaments"]) {
                const int file = f.value("file", 0);
                if (file < 1 || size_t(file) > count) continue;
                const std::set<std::string> changed = project_changed(lists[file]);
                project_changed(listed[file], &left.unknown);
                answer["filaments"].push_back(plan_filament(project, size_t(file - 1), count, size_t(file - 1) < names.size() ? names[file - 1] : std::string(),
                                                            bases[file], changed, f.value("preset", std::string()), self_index, left));
            }
        const DynamicPrintConfig& own = g_bundle->printers.get_edited_preset().config;
        answer["sameModel"] = !text_of(project, "printer_model").empty() && text_of(project, "printer_model") == text_of(own, "printer_model");
        auto nozzle = [](const DynamicPrintConfig& c) { auto* o = c.option<ConfigOptionFloats>("nozzle_diameter"); return o && !o->values.empty() ? o->values.front() : 0.; };
        answer["nozzle"] = nozzle(project);
        answer["ownNozzle"] = nozzle(own);
        answer["bedType"] = project.has("curr_bed_type") ? project.opt_serialize("curr_bed_type") : std::string();
        // the printer settings the project had changed, as far as the printer in use differs in them
        for (const std::string& key : project_changed(lists[count + 1])) {
            const ConfigOption* theirs = project.option(key);
            const ConfigOption* mine   = own.option(key);
            if (theirs && mine && edit_text(*theirs, false) != edit_text(*mine, false)) ++left.printer;
        }
        answer["left"] = {{"gcode", left.gcode}, {"unknown", left.unknown}, {"printer", left.printer}};
        return out(env, answer);
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

extern "C" JNIEXPORT void JNICALL Java_app_orcamobile_core_OrcaCore_cancel(JNIEnv*, jobject)
{
    if (Print* p = g_print.load()) p->cancel();
}

// Which preset prints a material in each filament slot, for the printer in use. Two askers: the
// spools a printer says it holds, and the slots a change of printer left with a preset the new
// printer's lists don't show.
// Request: {types:["PLA","",…] (the material wanted in each place, "" = none), like:[the preset
// the slot had on the printer that was left: its namesake here is wanted, and its material where
// `types` says nothing and it is still loaded], current:[the preset of each slot of the plate],
// prefer:{"PLA": the preset the user last chose for it}, usual: the printer's default filament}
// → {ok, slots:[{preset, kind, have, material}]}, one per place:
//   "kept"   the slot's own preset is that material already: the user chose it and it stays,
//   "picked" another preset: the namesake of `like` for this printer, else the one another slot
//            prints this material with, else the one the user last chose for it, else `usual`
//            when it is that material, else Orca's (see preset_for_material),
//   "none"   nothing here prints that material: the slot is left as it is,
//   "empty"  no material is wanted in that place.
// `have` is the material of the slot's own preset, `material` the wanted one in Orca's words.
FN(matchFilaments)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        if (!g_bundle) return out(env, err("No printer chosen yet"));
        const json req = json::parse(jstr(env, jreq));
        const json nothing = json::array();
        const json& types   = req.contains("types") && req["types"].is_array() ? req["types"] : nothing;
        const json& current = req.contains("current") && req["current"].is_array() ? req["current"] : nothing;
        const json& like    = req.contains("like") && req["like"].is_array() ? req["like"] : nothing;
        const json prefer   = req.contains("prefer") && req["prefer"].is_object() ? req["prefer"] : json::object();
        auto text = [](const json& a, size_t i) { return i < a.size() && a[i].is_string() ? a[i].get<std::string>() : std::string(); };
        PresetCollection& fils = g_bundle->filaments;
        // the printer's own first choice of filament, taken for its material before a generic one
        const Preset* usual = fils.find_preset(req.value("usual", std::string()), false, true);
        if (!pickable(usual)) usual = nullptr;
        // among presets of one name, the one made for this printer model before one for any, and the user's own before Orca's
        std::string model = printer_model_of(g_bundle->printers.get_selected_preset());
        if (const size_t space = model.find(' '); space != std::string::npos) model = model.substr(space + 1);
        auto rank = [&model](const Preset& p) { return (!model.empty() && boost::algorithm::icontains(p.name, model) ? 2 : 0) + (is_own(p) ? 1 : 0); };

        // what the plate already prints each material with
        std::map<std::string, std::string> in_use;
        for (size_t i = 0; i < current.size(); ++i) {
            const Preset* p = fils.find_preset(text(current, i), false, true);
            if (pickable(p)) in_use.emplace(material_of(p->config), p->name);
        }
        json slots = json::array();
        for (size_t i = 0; i < std::max(types.size(), like.size()); ++i) {
            std::string material = spool_material(text(types, i));
            if (material.empty() && !text(like, i).empty())
                if (const Preset* model = fils.find_preset(text(like, i), false, true)) material = material_of(model->config);
            // nothing says what the old preset was made of (its brand is not loaded any more): its namesake here does
            if (const std::string wanted = short_name(text(like, i)); material.empty() && !wanted.empty())
                for (const Preset& p : fils)
                    if (pickable(&p) && boost::algorithm::iequals(short_name(p.name), wanted)) { material = material_of(p.config); break; }
            const Preset* mine = fils.find_preset(text(current, i), false, true);
            if (mine && !pickable(mine)) mine = nullptr;
            const std::string have = mine ? material_of(mine->config) : std::string();
            json slot{{"preset", mine ? mine->name : std::string()}, {"have", have}, {"material", material}, {"kind", "empty"}};
            if (material.empty()) { slots.push_back(slot); continue; }
            if (mine && have == material) { slot["kind"] = "kept"; slots.push_back(slot); continue; }
            const Preset* pick = nullptr;
            // The same filament as made for this printer ("Hyper PLA @K1-all" for "Hyper PLA @K1 Max_CFS-C-all"):
            // what the desktop does when the printer changes, where it goes by the preset's alias.
            if (const std::string wanted = short_name(text(like, i)); !wanted.empty())
                for (const Preset& p : fils)
                    if (pickable(&p) && material_of(p.config) == material && boost::algorithm::iequals(short_name(p.name), wanted) &&
                        (!pick || rank(p) > rank(*pick))) pick = &p;
            if (auto it = in_use.find(material); !pick && it != in_use.end()) pick = fils.find_preset(it->second, false, true);
            if (!pick && prefer.contains(material) && prefer[material].is_string()) {
                const Preset* chosen = fils.find_preset(prefer[material].get<std::string>(), false, true);
                if (pickable(chosen) && material_of(chosen->config) == material) pick = chosen;
            }
            if (!pick && usual && material_of(usual->config) == material) pick = usual;
            if (!pick) pick = preset_for_material(material);
            if (pick) { slot["kind"] = "picked"; slot["preset"] = pick->name; in_use.emplace(material, pick->name); }
            else slot["kind"] = "none";
            slots.push_back(slot);
        }
        return out(env, json{{"ok", true}, {"slots", slots}});
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

// ---------------------------------------------------------------- calibration tests
// The desktop's Calibration menu. A test is a model out of resources/calib on an otherwise empty
// plate, a handful of settings changed for it, and a note on the print saying which test it is: the
// G-code generator then changes the value under test as the print grows (GCode.cpp, "Calibration
// Layer-specific GCode"). The desktop does the first two in its GUI (Plater::calib_*), which is not
// part of this build. What follows does the same to a slice request, setting by setting: what the
// desktop puts on the edited presets goes into the request's overrides, on top of the user's own
// edits, and what it puts on the model goes on the model.
//
// One thing is done differently. The desktop tests the first filament of the project. Here the
// request says which slot is under test, so that a printer with a filament box prints the test with
// the spool it is about: the test's models print with that slot, and its filament settings go on
// that slot alone.

struct Calibration {
    Calib_Params params;
    size_t       filament = 0;        // the slot under test, from 0
    bool         one_filament = false;   // build() wants the settings as they are with that slot alone
    // Puts the test's models on the plate. `one` is the configuration with the slot under test as
    // its only filament, for the one test that asks for it.
    std::function<void(Model&, const DynamicPrintConfig&, const DynamicPrintConfig* one)> build;
    // The pattern test draws its lines itself; it keeps a reference to `params`.
    std::unique_ptr<CalibPressureAdvancePattern> pattern;
    // a pattern for every speed at every acceleration: what each is printed with, in the order they stand on the plate
    struct Batch { double speed, accel, flow; };
    std::vector<Batch> batch;
    // a batch with more patterns than the plate takes: `per_plate` to a print, of which this is number `part` from 0
    size_t part = 0, parts = 1, per_plate = 0;
    std::vector<std::string> notes;   // what the user should know about the test as it was made
    double tall = 0.;   // how tall it is standing upright, where it isn't printed so
};

// A setting the way a request's overrides are written. Takes the option over.
std::string written(const std::string& key, ConfigOption* opt)
{
    DynamicPrintConfig c;
    c.set_key_value(key, opt);
    return c.opt_serialize(key);
}

// The desktop's has_junction_deviation(): Marlin 2 with a junction deviation set drives corners by
// that, everything else by jerk.
bool has_junction_deviation(const DynamicPrintConfig& cfg)
{
    const auto* flavor = cfg.option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
    const auto* jd = cfg.option<ConfigOptionFloats>("machine_max_junction_deviation");
    return flavor && flavor->value == gcfMarlinFirmware && jd && !jd->values.empty() && jd->values.front() > 0.;
}

// A model out of resources/calib as objects of `model`, each centred on its own middle and not
// placed yet: most tests cut or resize theirs first. `origins` gets where each sat in the file, for
// the tests whose file lays several out. `whole` makes one object of everything in the file.
std::vector<ModelObject*> add_calib_models(Model& model, const std::string& file, bool whole, std::vector<Vec3d>* origins = nullptr)
{
    const fs::path path = fs::path(resources_dir()) / "calib" / file;
    if (!fs::exists(path)) throw Slic3r::RuntimeError("The model of this test is missing from the app: " + file);
    const Model read = Model::read_from_file(path.string(), nullptr, nullptr, LoadStrategy::LoadModel | LoadStrategy::AddDefaultInstances);
    std::vector<const ModelObject*> sources;
    for (const ModelObject* o : read.objects) sources.push_back(o);
    if (sources.empty()) throw Slic3r::RuntimeError("Nothing to print in " + file);
    std::vector<ModelObject*> made;
    const std::string stem = path.stem().string();
    if (whole) made.push_back(merge_objects(model, sources, stem));
    else
        for (const ModelObject* src : sources) {
            FileFacts facts;
            made.push_back(merge_objects(model, {src}, stem, &facts));
            if (origins) origins->push_back(facts.origin);
        }
    for (ModelObject* mo : made) mo->config.reset();   // nothing of the project the file was saved from
    return made;
}

// Keeps what of a model lies below (or above) a height measured up from its lowest point: the
// desktop's cut_horizontal() with KeepLower or KeepUpper. A height at or above its top leaves it whole.
void keep_part(ModelObject& mo, double height, bool lower)
{
    const TriangleMesh whole = mo.raw_mesh();
    const BoundingBoxf3 bb = whole.bounding_box();
    if (!(height < bb.size().z())) return;
    indexed_triangle_set above, below;
    cut_mesh(whole.its, float(bb.min.z() + std::max(height, 0.)), &above, &below, true);
    indexed_triangle_set& kept = lower ? below : above;
    its_remove_degenerate_faces(kept);
    its_compactify_vertices(kept);
    if (kept.indices.empty()) throw Slic3r::RuntimeError("Nothing is left of the test model with these values");
    const std::string name = mo.name;
    mo.clear_volumes();
    mo.add_volume(TriangleMesh(std::move(kept)))->name = name;
    mo.invalidate_bounding_box();
}

// Stands a test model on the plate with its middle at `at`.
void place_calib(ModelObject& mo, const Vec2d& at)
{
    mo.center_around_origin(false);
    Transform3d t = Transform3d::Identity();
    t.translation() = Vec3d(at.x(), at.y(), 0.);
    mo.instances.front()->set_transformation(Geometry::Transformation(t));
    mo.invalidate_bounding_box();
    mo.ensure_on_bed();
}

// The plate of a configuration: where its middle is, and whether `size` (x, y, height) fits on it.
BoundingBoxf plate_of(const DynamicPrintConfig& cfg)
{
    BoundingBoxf bed;
    if (auto* area = cfg.option<ConfigOptionPoints>("printable_area"))
        for (const Vec2d& pt : area->values) bed.merge(pt);
    if (!bed.defined) bed = BoundingBoxf(Vec2d(0, 0), Vec2d(220, 220));
    return bed;
}

void check_fits(const DynamicPrintConfig& cfg, const Vec3d& size)
{
    const BoundingBoxf bed = plate_of(cfg);
    const double height = cfg.has("printable_height") ? cfg.opt_float("printable_height") : 250.;
    const bool endless = cfg.has("belt_printer") && cfg.opt_bool("belt_printer") && cfg.has("belt_printer_infinite_y") && cfg.opt_bool("belt_printer_infinite_y");
    if (size.x() <= bed.size().x() + EPSILON && (endless || size.y() <= bed.size().y() + EPSILON) && size.z() <= height + EPSILON) return;
    char text[200];
    snprintf(text, sizeof text, "This test is %.0f × %.0f × %.0f mm, and the printer's plate takes %.0f × %.0f × %.0f mm. A shorter range makes a smaller test.",
             size.x(), size.y(), size.z(), bed.size().x(), bed.size().y(), height);
    throw Slic3r::RuntimeError(text);
}

// Room for `count` pieces of w × h on the plate, in rows read from the back left: `per_row` to a row where
// that fits, so that a row is one acceleration, or else as many as do. The whole stands in the middle.
// Fewer than `count` come back where the plate has no room for them all: whole rows of `per_row`, if one fits.
std::vector<Vec2d> grid_on_plate(const DynamicPrintConfig& cfg, double w, double h, size_t count, size_t per_row)
{
    const BoundingBoxf bed = plate_of(cfg);
    Polygon outline, keep_off;
    if (const auto* o = cfg.option<ConfigOptionPoints>("printable_area")) for (const Vec2d& pt : o->values) outline.append(scaled<coord_t>(pt));
    if (const auto* o = cfg.option<ConfigOptionPoints>("bed_exclude_area")) for (const Vec2d& pt : o->values) keep_off.append(scaled<coord_t>(pt));
    // on the plate with all four corners, which is what a round one asks for, and clear of what the printer keeps for itself
    auto free = [&](const Vec2d& at) {
        for (int k = 0; k < 4; ++k) {
            const Vec2d corner = at + Vec2d((k & 1 ? .5 : -.5) * w, (k & 2 ? .5 : -.5) * h);
            if (outline.size() > 2 && !outline.contains(scaled<coord_t>(corner)) && (outline.point_projection(scaled<coord_t>(corner)) - scaled<coord_t>(corner)).cast<double>().norm() > scaled<double>(0.01)) return false;
        }
        if (keep_off.size() < 3) return true;
        const auto off = unscaled(get_extents(keep_off));
        return !(at.x() - w / 2 < off.max.x() && at.x() + w / 2 > off.min.x() && at.y() - h / 2 < off.max.y() && at.y() + h / 2 > off.min.y());
    };
    const size_t most_cols = size_t(std::max(0., std::floor((bed.size().x() + EPSILON) / w))), most_rows = size_t(std::max(0., std::floor((bed.size().y() + EPSILON) / h)));
    size_t room = 0;
    auto lay = [&](size_t cols, size_t n) {
        std::vector<Vec2d> at;
        const size_t rows = (n + cols - 1) / cols;
        if (cols > most_cols || rows > most_rows) return at;
        for (size_t i = 0; i < n; ++i) {
            const Vec2d p(bed.center().x() + (double(i % cols) - (cols - 1) / 2.) * w, bed.center().y() + ((rows - 1) / 2. - double(i / cols)) * h);
            if (!free(p)) return std::vector<Vec2d>();
            at.push_back(p);
        }
        return at;
    };
    std::vector<size_t> tries{per_row};
    for (size_t cols = most_cols; cols > 0; --cols) if (cols != per_row) tries.push_back(cols);
    auto best = [&](size_t n) {
        for (size_t cols : tries) if (auto at = lay(cols, n); !at.empty()) return at;
        return std::vector<Vec2d>();
    };
    if (auto at = best(count); !at.empty()) return at;
    for (size_t cols = 1; cols <= most_cols; ++cols) for (size_t n = std::min(count, cols * most_rows); n > room; --n) if (!lay(cols, n).empty()) room = n;
    if (room > per_row) room -= room % per_row;
    for (; room > 0; --room) if (auto at = best(room); !at.empty()) return at;
    return {};
}

// ORCA-Belt, belt_calib_rotation_params(): the turn that stands a model upright in the tilted layers of a belt
// printer. False for every other printer, and for a belt whose layers aren't tilted.
bool belt_turn(const DynamicPrintConfig& cfg, double& angle, Vec3d& axis)
{
    if (!cfg.has("belt_printer") || !cfg.opt_bool("belt_printer")) return false;
    const auto* about = cfg.option<ConfigOptionEnum<BeltRotationAxis>>("belt_slice_rotation");
    const auto* tilt = cfg.option<ConfigOptionFloat>("belt_slice_rotation_angle");
    if (!about || !tilt) return false;
    if (about->value == BeltRotationAxis::X) axis = Vec3d::UnitX();
    else if (about->value == BeltRotationAxis::Y) axis = Vec3d::UnitY();
    else return false;
    angle = -Geometry::deg2rad(tilt->value);
    return std::abs(angle) > EPSILON;
}

// Where the first piece of a test begins on a belt, its wedge included: a little after the start, as the desktop's
// row of temperature blocks, and past the line the printer purges there. A test in the middle of a long belt would have the printer run half of it empty first.
constexpr double BELT_START = 25.;

// ORCA-Belt, Plater::_calib_apply_belt_mode(). The tests are read by height, and their models are drawn for level
// layers. Turned back by the belt's tilt a model stands upright in the slicer, so that every band of it keeps its
// meaning; on the belt it leans, and a wedge of support fills what is open under its base.
void lean_on_belt(Model& model, const DynamicPrintConfig& cfg)
{
    double angle = 0.;
    Vec3d axis = Vec3d::UnitX();
    if (!belt_turn(cfg, angle, axis)) return;
    const Matrix3d turn = Eigen::AngleAxisd(angle, axis).toRotationMatrix();
    const double wedge = std::abs(std::tan(angle));
    double ahead = 0.; // how far the longest wedge reaches ahead of its model
    std::vector<ModelObject*> sorted;
    for (ModelObject* mo : model.objects) {
        // Tree supports in the one style that reaches down to the belt, and only under the base: what a test has of
        // overhangs is there to be printed without. The desktop leaves it at manual supports, which in this version of
        // Orca put nothing there: they look for a base in the lowest layer, and on a belt that one is empty.
        const BoundingBoxf3 upright = mo->raw_mesh_bounding_box();
        const Vec3d footprint = upright.size();
        TriangleMesh base = make_cube(footprint.x(), footprint.y(), std::min(1., footprint.z()));
        base.translate(upright.min.cast<float>());
        if (axis.x() > 0.) ahead = std::max(ahead, footprint.y() * std::abs(std::sin(angle)) * wedge);
        mo->add_volume(std::move(base), ModelVolumeType::SUPPORT_ENFORCER)->name = "base";
        // the engine refuses a brim around a spiral on a belt, and the wedge is what holds the model there
        if (cfg.opt_bool("spiral_mode")) mo->config.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btNoBrim));
        mo->config.set_key_value("enable_support", new ConfigOptionBool(true));
        mo->config.set_key_value("support_type", new ConfigOptionEnum<SupportType>(stTree));
        mo->config.set_key_value("support_style", new ConfigOptionEnum<SupportMaterialStyle>(smsTreeHybrid));
        mo->config.set_key_value("support_on_build_plate_only", new ConfigOptionBool(false));
        mo->config.set_key_value("support_base_pattern", new ConfigOptionEnum<SupportMaterialPattern>(smpRectilinear));
        mo->instances.front()->rotate(turn);
        mo->invalidate_bounding_box();
        mo->ensure_on_bed();
        sorted.push_back(mo);
    }
    // A wedge reaches ahead of its model by about the model's own length: the rows of a test move apart for it.
    std::sort(sorted.begin(), sorted.end(), [](const ModelObject* a, const ModelObject* b) { return a->instances.front()->get_offset(Y) < b->instances.front()->get_offset(Y); });
    std::vector<std::vector<ModelObject*>> rows;
    double row_y = 0.;
    for (ModelObject* mo : sorted) {
        const double y = mo->instances.front()->get_offset(Y);
        if (rows.empty() || y - row_y > 1.) rows.emplace_back();
        rows.back().push_back(mo);
        row_y = y;
    }
    double cursor = BELT_START + ahead;
    BoundingBoxf3 all;
    for (const std::vector<ModelObject*>& row : rows) {
        double from = std::numeric_limits<double>::max(), to = std::numeric_limits<double>::lowest();
        for (ModelObject* mo : row) {
            const BoundingBoxf3 bb = mo->instance_bounding_box(0);
            from = std::min(from, bb.min.y()); to = std::max(to, bb.max.y());
        }
        for (ModelObject* mo : row) {
            ModelInstance* one = mo->instances.front();
            one->set_offset(Y, one->get_offset(Y) + cursor - from);
            mo->invalidate_bounding_box();
            all.merge(mo->instance_bounding_box(0));
        }
        cursor += (to - from) * (1. + wedge) + 5.;
    }
    check_fits(cfg, all.size());
}

// Reads a test out of `req["calib"]` and writes the settings it needs into the request's overrides.
// {test: temp | flow | pa_tower | pa_line | pa_pattern | retraction | max_flow | vfa | shaper_freq |
//  shaper_damp | cornering, slot (from 1), start, end, step, resize? (temp, vfa: sized for the nozzle),
//  linear?, pass? 1|2, monotonic? (flow), numbers? (pa_line),
//  speeds?, accels? [mm/s…], [mm/s²…] (pa_pattern: one for each pair), part? (which plate of them, from 0),
//  model? 0 ringing tower | 1 fast tower | 2 SCV-V2 (cornering), shaper?, freqX, freqY (shaper tests),
//  freqEndX, freqEndY (shaper_freq, whose damping is `start`)}
std::unique_ptr<Calibration> plan_calibration(json& req)
{
    const json c = req.at("calib");
    const std::string test = c.value("test", std::string());
    // the settings as the user has them: what the tests work their own out from
    const Setup base = build_config(req);
    const DynamicPrintConfig& cfg = base.config;
    double belt_angle = 0.;
    Vec3d belt_axis = Vec3d::UnitX();
    const bool leans = belt_turn(cfg, belt_angle, belt_axis);
    // Plater::calib_pa keeps these two from belts until they are proven there
    if (leans && (test == "pa_line" || test == "pa_pattern"))
        throw Slic3r::RuntimeError("On a belt printer pressure advance is found with the tower: Orca doesn't draw its lines and patterns on a belt yet.");

    auto calib = std::make_unique<Calibration>();
    Calibration* self = calib.get();
    Calib_Params& p = calib->params;
    const size_t fi = (size_t)std::clamp(c.value("slot", 1), 1, (int)base.filaments) - 1;
    const size_t ni = std::min(fi, (size_t)base.nozzles - 1);   // its nozzle: see filament_map in build_config
    calib->filament = fi;
    p.extruder_id = (int)ni;
    p.start = c.value("start", 0.);
    p.end   = c.value("end", 0.);
    p.step  = c.value("step", 0.);

    if (!req.contains("overrides") || !req["overrides"].is_object()) req["overrides"] = json::object();
    json& ovr = req["overrides"];
    for (const char* part : {"print", "printer"})
        if (!ovr.contains(part) || !ovr[part].is_object()) ovr[part] = json::object();
    json& slot_edits = req["filaments"][fi]["overrides"];
    if (!slot_edits.is_object()) slot_edits = json::object();
    auto print    = [&](const char* key, ConfigOption* o) { ovr["print"][key] = written(key, o); };
    auto printer  = [&](const char* key, ConfigOption* o) { ovr["printer"][key] = written(key, o); };
    auto filament = [&](const char* key, ConfigOption* o) { slot_edits[key] = written(key, o); };

    auto at = [&](const char* key, size_t i) { const auto* o = cfg.option<ConfigOptionFloats>(key); return o && !o->values.empty() ? o->get_at(i) : 0.; };
    const double nozzle     = at("nozzle_diameter", ni) > 0. ? at("nozzle_diameter", ni) : 0.4;
    const double max_flow   = at("filament_max_volumetric_speed", fi);
    const double flow_ratio = at("filament_flow_ratio", fi) > 0. ? at("filament_flow_ratio", fi) : 1.;
    const Vec2d  middle     = plate_of(cfg).center();
    const int    slot       = int(fi) + 1;
    // the layers a nozzle must be allowed to print for a test that sets its own height
    auto allow_layer = [&](double height) {
        auto* max_lh = cfg.option<ConfigOptionFloats>("max_layer_height");
        if (!max_lh || max_lh->values.empty()) return;
        auto* raised = new ConfigOptionFloats(*max_lh);
        bool changed = false;
        for (double& v : raised->values) if (v < height) { v = height; changed = true; }
        if (changed) printer("max_layer_height", raised); else delete raised;
    };
    auto finish = [slot](ModelObject& mo, const DynamicPrintConfig& now, const Vec2d& where) {
        mo.config.set_key_value("extruder", new ConfigOptionInt(slot));
        place_calib(mo, where);
        check_fits(now, mo.instance_bounding_box(0).size());
    };
    auto range_error = [](const char* what) { return Slic3r::RuntimeError(std::string("These values don't make a test: ") + what); };
    printer("resonance_avoidance", new ConfigOptionBool(false));
    // The desktop starts a test in a project of its own. Here the settings in use are the plate's,
    // and what was switched on for the models on it has no place on a test: supports under a
    // tower that is there to show overhangs, a fuzzy skin on a wall that is read by its surface,
    // objects printed one after the other where a test's pieces stand side by side. A test that is
    // printed as a spiral says so itself, further down.
    print("enable_support", new ConfigOptionBool(false));
    print("raft_layers", new ConfigOptionInt(0));
    print("fuzzy_skin", new ConfigOptionEnum<FuzzySkinType>(FuzzySkinType::Disabled_fuzzy));
    print("spiral_mode", new ConfigOptionBool(false));
    print("ironing_type", new ConfigOptionEnum<IroningType>(IroningType::NoIroning));
    print("print_sequence", new ConfigOptionEnum<PrintSequence>(PrintSequence::ByLayer));

    if (test == "temp") {
        // Plater::calib_temp
        const long start = lround(p.start), end = lround(p.end);
        if (start > 500 || end < 155 || start < end + 5) throw range_error("temperatures from 155 to 500 °C, the first at least 5 °C above the last.");
        p.mode = CalibMode::Calib_Temp_Tower;
        p.start = (double)start; p.end = (double)end; p.step = 5.;
        const bool resize = p.nozzle_based_resize = c.value("resize", true);
        filament("nozzle_temperature_initial_layer", new ConfigOptionInt((int)start));
        filament("nozzle_temperature", new ConfigOptionInt((int)start));
        print("enable_wrapping_detection", new ConfigOptionBool(false));
        if (resize || leans) print("initial_layer_print_height", new ConfigOptionFloat(nozzle / 2));
        if (leans) calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig*) {
            // Plater::_calib_temp_belt_sectioned: a tall tower makes no sense on a belt. Every temperature gets a block of
            // its own, far enough apart for each to be finished before the next begins. Orca reads a block's
            // temperature from its name.
            const double block = 10., k = nozzle / 0.4, cot = 1. / std::max(0.1, std::tan(std::abs(belt_angle)));
            double cursor = BELT_START;
            BoundingBoxf3 all;
            for (long temp = lround(start); temp >= lround(end); temp -= 5) {
                ModelObject* mo = add_calib_models(model, "temperature_tower/temperature_tower.drc", true).front();
                const double from = double(lround((500 - temp) / 5.)) * block;
                keep_part(*mo, from + block - EPSILON, true);
                if (from > 0.) keep_part(*mo, from + EPSILON, false);
                if (std::abs(k - 1.) > EPSILON) mo->scale(k, k, k);
                mo->name = "temp_" + std::to_string(temp);
                mo->config.set_key_value("extruder", new ConfigOptionInt(slot));
                mo->config.set_key_value("layer_height", new ConfigOptionFloat(nozzle / 2));
                mo->config.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
                mo->config.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
                mo->config.set_key_value("overhang_reverse", new ConfigOptionBool(false));
                mo->config.set_key_value("precise_z_height", new ConfigOptionBool(false));
                place_calib(*mo, middle);
                const Vec3d size = mo->instance_bounding_box(0).size();
                ModelInstance* one = mo->instances.front();
                one->set_offset(Y, one->get_offset(Y) + cursor - mo->instance_bounding_box(0).min.y());
                mo->invalidate_bounding_box();
                all.merge(mo->instance_bounding_box(0));
                cursor += size.y() + size.z() * cot + 5.;
            }
            check_fits(now, all.size());
        };
        else calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig*) {
            ModelObject* mo = add_calib_models(model, "temperature_tower/temperature_tower.drc", true).front();
            mo->name = "temperature_tower";   // printers list a print's objects by name
            // the model is a block of 10 mm for every 5 °C from 500 °C down: what is hotter than the
            // first temperature comes off below, what is colder than the last comes off the top
            const double block = 10.;
            keep_part(*mo, double(lround((500 - end) / 5. + 1)) * block - EPSILON, true);
            const long below = lround((500 - start) / 5.);
            if (below > 0) keep_part(*mo, double(below) * block + EPSILON, false);
            const double k = nozzle / 0.4;
            if (resize && std::abs(k - 1.) > EPSILON) mo->scale(k, k, k);
            if (resize) mo->config.set_key_value("layer_height", new ConfigOptionFloat(nozzle / 2));
            mo->config.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterOnly));
            mo->config.set_key_value("brim_width", new ConfigOptionFloat(5.));
            mo->config.set_key_value("brim_object_gap", new ConfigOptionFloat(0.));
            mo->config.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
            mo->config.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
            mo->config.set_key_value("overhang_reverse", new ConfigOptionBool(false));
            mo->config.set_key_value("precise_z_height", new ConfigOptionBool(false));
            finish(*mo, now, middle);
        };
    } else if (test == "flow") {
        // Plater::calib_flowrate + adjust_settings_for_flowrate_calib
        const bool linear = c.value("linear", true);
        const int  pass   = c.value("pass", 1) == 2 ? 2 : 1;
        const InfillPattern pattern = c.value("monotonic", false) ? ipMonotonic : ipArchimedeanChords;
        p.mode = CalibMode::Calib_Flow_Rate;
        const double layer = nozzle / 2.;
        const double first = std::max(cfg.opt_float("initial_layer_print_height"), layer);
        const double line  = nozzle * 1.2;
        // the fastest the blocks' solid layers may print without asking the filament for more than it melts
        auto capped = [&](const char* key) {
            const double asked = cfg.get_abs_value_at(key, ni);
            if (!(max_flow > 0.)) return std::floor(asked);
            const Flow flow((float)line, (float)layer, (float)nozzle);
            const double limit = linear ? max_flow / (flow.mm3_per_mm() * (flow_ratio + (pass == 2 ? 0.035 : 0.05)) / flow_ratio)
                                        : max_flow / (flow.mm3_per_mm() * (pass == 1 ? 1.2 : 1.));
            return std::floor(std::min(asked, limit));
        };
        const double solid_speed = capped("internal_solid_infill_speed"), top_speed = capped("top_surface_speed");
        print("layer_height", new ConfigOptionFloat(layer));
        print("alternate_extra_wall", new ConfigOptionBool(false));
        print("initial_layer_print_height", new ConfigOptionFloat(first));
        print("reduce_crossing_wall", new ConfigOptionBool(true));
        print("enable_wrapping_detection", new ConfigOptionBool(false));
        print("max_volumetric_extrusion_rate_slope", new ConfigOptionFloat(0.));
        const char* file = linear ? (pass == 1 ? "filament_flow/Orca-LinearFlow.3mf" : "filament_flow/Orca-LinearFlow_fine.3mf")
                                  : (pass == 1 ? "filament_flow/flowrate-test-pass1.3mf" : "filament_flow/flowrate-test-pass2.3mf");
        calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig*) {
            std::vector<Vec3d> origins;
            const std::vector<ModelObject*> blocks = add_calib_models(model, file, false, &origins);
            // drawn for a 0.4 mm nozzle and 2 mm high: ten layers high for this one, and wider only for a much bigger nozzle
            const double xy = nozzle / 0.6 > 1.2 ? nozzle / 0.6 : 1., z = (first + 9 * layer) / 2.;
            BoundingBoxf3 all;
            for (size_t i = 0; i < blocks.size(); ++i) {
                blocks[i]->scale(xy, xy, z);
                const Vec3d half = blocks[i]->raw_mesh_bounding_box().size() / 2.;
                all.merge(origins[i] * xy - half);
                all.merge(origins[i] * xy + half);
            }
            check_fits(now, all.size());
            for (size_t i = 0; i < blocks.size(); ++i) {
                ModelObject& mo = *blocks[i];
                ModelConfig& own = mo.config;
                own.set_key_value("wall_loops", new ConfigOptionInt(1));
                own.set_key_value("only_one_wall_top", new ConfigOptionBool(true));
                own.set_key_value("thick_internal_bridges", new ConfigOptionBool(false));
                own.set_key_value("enable_extra_bridge_layer", new ConfigOptionEnum<EnableExtraBridgeLayer>(eblDisabled));
                own.set_key_value("internal_bridge_density", new ConfigOptionPercent(100));
                own.set_key_value("sparse_infill_density", new ConfigOptionPercent(35));
                own.set_key_value("min_width_top_surface", new ConfigOptionFloatOrPercent(100, true));
                own.set_key_value("bottom_shell_layers", new ConfigOptionInt(2));
                own.set_key_value("top_shell_layers", new ConfigOptionInt(5));
                own.set_key_value("top_shell_thickness", new ConfigOptionFloat(0));
                own.set_key_value("bottom_shell_thickness", new ConfigOptionFloat(0));
                own.set_key_value("detect_thin_wall", new ConfigOptionBool(true));
                own.set_key_value("filter_out_gap_fill", new ConfigOptionFloat(0));
                own.set_key_value("sparse_infill_pattern", new ConfigOptionEnum<InfillPattern>(ipRectilinear));
                own.set_key_value("top_surface_line_width", new ConfigOptionFloatOrPercent(line, false));
                own.set_key_value("internal_solid_infill_line_width", new ConfigOptionFloatOrPercent(line, false));
                own.set_key_value("top_surface_pattern", new ConfigOptionEnum<InfillPattern>(pattern));
                own.set_key_value("top_solid_infill_flow_ratio", new ConfigOptionFloatsNullable(1, 1.));
                own.set_key_value("infill_direction", new ConfigOptionFloat(45));
                own.set_key_value("solid_infill_direction", new ConfigOptionFloat(135));
                own.set_key_value("center_of_surface_pattern", new ConfigOptionEnum<CenterOfSurfacePattern>(CenterOfSurfacePattern::Each_Surface));
                own.set_key_value("separated_infills", new ConfigOptionBool(false));
                own.set_key_value("align_infill_direction_to_model", new ConfigOptionBool(true));
                own.set_key_value("ironing_type", new ConfigOptionEnum<IroningType>(IroningType::NoIroning));
                own.set_key_value("internal_solid_infill_speed", new ConfigOptionFloatsNullable(1, solid_speed));
                own.set_key_value("top_surface_speed", new ConfigOptionFloatsNullable(1, top_speed));
                own.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
                own.set_key_value("gap_fill_target", new ConfigOptionEnum<GapFillTarget>(GapFillTarget::gftNowhere));
                // the order the top is drawn in, which makes the lip the test is read by
                own.set_key_value("calib_flowrate_topinfill_special_order", new ConfigOptionBool(true));
                own.set_key_value("top_surface_fill_order", new ConfigOptionEnum<SurfaceFillOrder>(SurfaceFillOrder::Default));
                // each block is named after what it adds to the flow: "flowrate_m5" prints with 5 % less
                std::string number = mo.name.size() > 9 ? mo.name.substr(9) : std::string("0");
                if (number[0] == 'm') number[0] = '-';
                const double modifier = strtod(number.c_str(), nullptr);
                own.set_key_value("print_flow_ratio", new ConfigOptionFloat(linear ? (flow_ratio + modifier) / flow_ratio : 1. + modifier / 100.));
                own.set_key_value("extruder", new ConfigOptionInt(slot));
                // laid out as the file has them, around the middle of the plate
                const Vec3d where = origins[i] * xy - all.center();
                place_calib(mo, Vec2d(middle.x() + where.x(), middle.y() + where.y()));
            }
        };
    } else if (test == "pa_tower" || test == "pa_line" || test == "pa_pattern") {
        // Plater::calib_pa
        if (p.start < 0. || p.step < 10 * EPSILON || p.end < p.start + p.step) throw range_error("a first value of 0 or more, a step of 0.001 or more, and a last value above the first.");
        print("overhang_reverse", new ConfigOptionBool(false));
        print("precise_z_height", new ConfigOptionBool(false));
        print("wipe_inward", new ConfigOptionBool(false));
        if (test == "pa_tower") {
            // Plater::_calib_pa_tower
            p.mode = CalibMode::Calib_PA_Tower;
            print("enable_wrapping_detection", new ConfigOptionBool(false));
            filament("slow_down_layer_time", new ConfigOptionFloat(1.));
            // the walls as fast as the filament melts (update_speed_parameter)
            double line = cfg.get_abs_value("line_width", nozzle);
            if (line <= 0.) line = Flow::auto_extrusion_width(frPerimeter, (float)nozzle);
            const double fastest = max_flow / Flow((float)line, (float)cfg.opt_float("layer_height"), (float)nozzle).mm3_per_mm();
            if (fastest > 0.) {
                print("outer_wall_speed", new ConfigOptionFloat(fastest));
                print("inner_wall_speed", new ConfigOptionFloat(fastest));
            }
            print("max_volumetric_extrusion_rate_slope", new ConfigOptionFloat(0.));
            const double height = std::ceil((p.end - p.start) / p.step) + 1.;
            calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig*) {
                ModelObject* mo = add_calib_models(model, "pressure_advance/tower_with_seam.drc", true).front();
                mo->name = "pressure_advance_tower";
                ModelConfig& own = mo->config;
                own.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
                own.set_key_value("seam_position", new ConfigOptionEnum<SeamPosition>(spRear));
                own.set_key_value("wall_loops", new ConfigOptionInt(2));
                own.set_key_value("top_shell_layers", new ConfigOptionInt(0));
                own.set_key_value("bottom_shell_layers", new ConfigOptionInt(0));
                own.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
                own.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btEar));
                own.set_key_value("brim_object_gap", new ConfigOptionFloat(0.));
                own.set_key_value("brim_ears_max_angle", new ConfigOptionFloat(135.));
                own.set_key_value("brim_width", new ConfigOptionFloat(6.));
                own.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
                // one millimetre of tower for every step
                keep_part(*mo, height, true);
                finish(*mo, now, middle);
            };
        } else if (test == "pa_line") {
            p.mode = CalibMode::Calib_PA_Line;
            p.print_numbers = c.value("numbers", true);
            calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig*) {
                ModelObject* mo = add_calib_models(model, "pressure_advance/pressure_advance_test.drc", true).front();
                mo->name = "pressure_advance_lines";
                finish(*mo, now, middle);
            };
        } else {
            // Plater::_calib_pa_pattern, for one pattern
            p.mode = CalibMode::Calib_PA_Pattern;
            p.print_numbers = true;
            filament("filament_retract_when_changing_layer", new ConfigOptionBool(false));
            filament("filament_wipe", new ConfigOptionBool(false));
            printer("wipe", new ConfigOptionBool(false));
            printer("retract_when_changing_layer", new ConfigOptionBool(false));
            double accel = cfg.get_abs_value_at("outer_wall_acceleration", ni);
            if (accel == 0.) accel = cfg.get_abs_value_at("inner_wall_acceleration", ni);
            if (accel == 0.) accel = cfg.get_abs_value_at("default_acceleration", ni);
            // several speeds and accelerations: a pattern for each pair of them
            auto list = [&](const char* key) {
                std::vector<double> v;
                if (c.contains(key) && c[key].is_array()) for (const auto& x : c[key]) if (x.is_number()) v.push_back(x.get<double>());
                for (double x : v) if (!(x >= 1.)) throw range_error("speeds and accelerations of 1 or more.");
                return v;
            };
            std::vector<double> speeds = list("speeds"), accels = list("accels");
            if (speeds.size() * accels.size() > 100) throw range_error("fewer speeds and accelerations.");
            const size_t part = size_t(std::max(0, c.value("part", 0)));
            // the highest one decides, as each pattern is drawn with its own (Plater::_calib_pa_pattern)
            if (!accels.empty()) accel = *std::max_element(accels.begin(), accels.end());
            print("outer_wall_acceleration", new ConfigOptionFloat(accel));
            print("print_sequence", new ConfigOptionEnum<PrintSequence>(PrintSequence::ByLayer));
            if (has_junction_deviation(cfg)) print("default_junction_deviation", new ConfigOptionFloat(0.));
            else if (cfg.get_abs_value_at("default_jerk", ni) > 0.) {
                double jerk = cfg.get_abs_value_at("outer_wall_jerk", ni);
                if (jerk == 0.) jerk = cfg.get_abs_value_at("inner_wall_jerk", ni);
                if (jerk == 0.) jerk = cfg.get_abs_value_at("default_jerk", ni);
                for (const char* key : {"default_jerk", "outer_wall_jerk", "inner_wall_jerk", "top_surface_jerk", "infill_jerk", "travel_jerk"})
                    print(key, new ConfigOptionFloat(jerk));
            }
            const SuggestedConfigCalibPAPattern suggested;
            for (const auto& [key, values] : suggested.floats_pairs) print(key.c_str(), new ConfigOptionFloat(values[0]));
            for (const auto& [key, ratio] : suggested.nozzle_ratio_pairs) print(key.c_str(), new ConfigOptionFloatOrPercent(nozzle * ratio / 100, false));
            for (const auto& [key, value] : suggested.int_pairs) print(key.c_str(), new ConfigOptionInt(value));
            print(suggested.brim_pair.first.c_str(), new ConfigOptionEnum<BrimType>(suggested.brim_pair.second));
            print("enable_wrapping_detection", new ConfigOptionBool(false));
            // as fast as the walls go, 100 mm/s at least, and no faster than the filament melts
            if (speeds.empty()) speeds = {CalibPressureAdvance::find_optimal_PA_speed(cfg, nozzle * 1.125, cfg.opt_float("layer_height"), (int)ni, (int)fi)};
            if (accels.empty()) accels = {accel};
            print("outer_wall_speed", new ConfigOptionFloat(speeds.front()));
            calib->one_filament = true;
            calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig* one) {
                // The pattern is drawn by a writer of its own beside a small block that is sliced the
                // usual way, and reads the filament's values at places of its own choosing: it gets the
                // settings with this filament as the only one.
                const bool bbl = is_bbl(*one);
                ModelObject* handle = model.add_object();
                handle->name = "pa_pattern";
                handle->add_volume(make_cube(5., 5., 1.));
                handle->add_instance();
                handle->config.set_key_value("extruder", new ConfigOptionInt(slot));
                self->pattern = std::make_unique<CalibPressureAdvancePattern>(self->params, *one, bbl, *handle, Vec3d::Zero());
                CalibPressureAdvancePattern& pattern = *self->pattern;
                const Vec3d cell(pattern.print_size_x() + 4., pattern.print_size_y() + 4., pattern.max_layer_z());
                const size_t every = speeds.size() * accels.size();
                if (every == 1) check_fits(now, cell);
                std::vector<Vec2d> places = every == 1 ? std::vector<Vec2d>{middle} : grid_on_plate(now, cell.x(), cell.y(), every, speeds.size());
                if (places.empty()) {
                    check_fits(now, cell);
                    throw Slic3r::RuntimeError("The plate has no room for a pattern of this size. Fewer values in the range make it smaller.");
                }
                self->per_plate = places.size();
                self->parts = (every + self->per_plate - 1) / self->per_plate;
                self->part = std::min(part, self->parts - 1);
                const size_t first = self->part * self->per_plate, count = std::min(self->per_plate, every - first);
                if (count < places.size()) places = grid_on_plate(now, cell.x(), cell.y(), count, speeds.size());
                if (places.size() < count) throw Slic3r::RuntimeError("The plate has no room for the last patterns of this batch. Fewer speeds or accelerations make it fit.");
                if (self->parts > 1) {
                    char text[200];
                    snprintf(text, sizeof text, "This is plate %d of %d of the batch, with patterns %d to %d of %d. The others are sliced from the page of the test.",
                             int(self->part + 1), int(self->parts), int(first + 1), int(first + count), int(every));
                    self->notes.push_back(text);
                }
                handle->clear_volumes();
                handle->add_volume(make_cube(pattern.handle_xy_size(), pattern.handle_xy_size(), pattern.max_layer_z()));
                const Vec3d off = pattern.handle_pos_offset();
                for (size_t i = 1; i < count; ++i) model.add_object(*handle);
                CustomGCode::Info all;
                for (size_t i = 0; i < count; ++i) {
                    ModelObject& mo = *model.objects[i];
                    const double speed = speeds[(first + i) % speeds.size()], hard = accels[(first + i) / speeds.size()];
                    if (every > 1) {
                        mo.name = "pa_pattern_" + std::to_string(int(speed)) + "_" + std::to_string(int(hard));
                        mo.config.set_key_value("outer_wall_speed", new ConfigOptionFloatsNullable(1, speed));
                        mo.config.set_key_value("outer_wall_acceleration", new ConfigOptionFloatsNullable(1, hard));
                    }
                    place_calib(mo, Vec2d(places[i].x() + off.x(), places[i].y() + off.y()));
                    CustomGCode::Info own = pattern.generate_custom_gcodes(*one, bbl, mo, Vec3d::Zero());
                    // the whole batch is told, so that one table comes of all its plates: the plastic goes with the speed
                    if (i == 0) for (size_t k = 0; k < every; ++k) {
                        const double fast = speeds[k % speeds.size()];
                        self->batch.push_back({fast, accels[k / speeds.size()], pattern.flow_val() * fast / speed});
                    }
                    // layer by layer, one pattern after the other (Plater::_calib_pa_pattern_gen_gcode)
                    if (i == 0) all = std::move(own);
                    else for (size_t l = 0; l < all.gcodes.size() && l < own.gcodes.size(); ++l) all.gcodes[l].extra += own.gcodes[l].extra;
                }
                model.curr_plate_index = 0;
                model.plates_custom_gcodes[0] = std::move(all);
            };
        }
    } else if (test == "retraction") {
        // Plater::calib_retraction
        if (p.start < 0. || p.step <= 0. || p.end < p.start + p.step) throw range_error("a first length of 0 or more, a step above 0, and a last length above the first.");
        p.mode = CalibMode::Calib_Retraction_tower;
        const double layer = nozzle <= 0.1 ? 0.05 : nozzle <= 0.2 ? 0.1 : 0.2;
        print("enable_wrapping_detection", new ConfigOptionBool(false));
        print("wipe_inward", new ConfigOptionBool(false));
        print("initial_layer_print_height", new ConfigOptionFloat(layer));
        allow_layer(layer);
        printer("use_firmware_retraction", new ConfigOptionBool(false));
        const double height = 1. + 0.4 + (p.end - p.start) / p.step - EPSILON;
        calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig*) {
            ModelObject* mo = add_calib_models(model, "retraction/retraction_tower.drc", true).front();
            mo->name = "retraction_tower";
            ModelConfig& own = mo->config;
            own.set_key_value("wall_loops", new ConfigOptionInt(2));
            own.set_key_value("top_shell_layers", new ConfigOptionInt(0));
            own.set_key_value("bottom_shell_layers", new ConfigOptionInt(3));
            own.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
            own.set_key_value("layer_height", new ConfigOptionFloat(layer));
            own.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
            own.set_key_value("seam_position", new ConfigOptionEnum<SeamPosition>(spAligned));
            own.set_key_value("wall_sequence", new ConfigOptionEnum<WallSequence>(WallSequence::InnerOuter));
            own.set_key_value("overhang_reverse", new ConfigOptionBool(false));
            own.set_key_value("precise_z_height", new ConfigOptionBool(false));
            own.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
            keep_part(*mo, height, true);
            finish(*mo, now, middle);
        };
    } else if (test == "max_flow") {
        // Plater::calib_max_vol_speed
        if (p.start <= 0. || p.step <= 0. || p.end < p.start + p.step) throw range_error("a first speed above 0, a step above 0, and a last speed above the first.");
        p.mode = CalibMode::Calib_Vol_speed_Tower;
        const double line = nozzle * 1.75, layer = nozzle * 0.8;
        allow_layer(layer);
        filament("filament_max_volumetric_speed", new ConfigOptionFloat(std::max(max_flow, 200.)));
        filament("slow_down_layer_time", new ConfigOptionFloat(0.));
        print("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
        print("spiral_mode", new ConfigOptionBool(true));
        print("spiral_starting_flow_ratio", new ConfigOptionFloat(1.));
        print("max_volumetric_extrusion_rate_slope", new ConfigOptionFloat(0.));
        print("enable_wrapping_detection", new ConfigOptionBool(false));
        const double height = (p.end - p.start + 1.) / p.step;
        const double bed_x = plate_of(cfg).size().x();
        // the print is told the speed of the nozzle; the test is asked for in volume
        const double mm3_per_mm = Flow((float)line, (float)layer, (float)nozzle).mm3_per_mm() * flow_ratio;
        p.start /= mm3_per_mm; p.end /= mm3_per_mm; p.step /= mm3_per_mm;
        calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig*) {
            ModelObject* mo = add_calib_models(model, "volumetric_speed/SpeedTestStructure.drc", true).front();
            mo->name = "max_flow_test";
            const double room = (bed_x - 10.) / mo->raw_mesh_bounding_box().size().x();
            if (room < 1.) mo->scale(room, 1., 1.);
            ModelConfig& own = mo->config;
            own.set_key_value("enable_overhang_speed", new ConfigOptionBoolsNullable(1, false));
            own.set_key_value("wall_loops", new ConfigOptionInt(1));
            own.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
            own.set_key_value("top_shell_layers", new ConfigOptionInt(0));
            own.set_key_value("bottom_shell_layers", new ConfigOptionInt(0));
            own.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
            own.set_key_value("outer_wall_line_width", new ConfigOptionFloatOrPercent(line, false));
            own.set_key_value("layer_height", new ConfigOptionFloat(layer));
            own.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterAndInner));
            own.set_key_value("brim_width", new ConfigOptionFloat(5.));
            own.set_key_value("brim_object_gap", new ConfigOptionFloat(0.));
            own.set_key_value("precise_z_height", new ConfigOptionBool(false));
            keep_part(*mo, height, true);
            finish(*mo, now, middle);
        };
    } else if (test == "vfa") {
        // Plater::calib_VFA, and the check VFA_Test_Dlg makes before it
        if (p.start <= 10. || p.step <= 0. || p.end < p.start + p.step) throw range_error("a first speed above 10 mm/s, a step above 0, and a last speed above the first.");
        p.mode = CalibMode::Calib_VFA_Tower;
        const bool resize = p.nozzle_based_resize = c.value("resize", true);
        const double layer = resize ? nozzle / 2. : cfg.opt_float("layer_height");
        p.vfa_layer_height = resize ? layer : 0.;
        filament("slow_down_layer_time", new ConfigOptionFloat(0.));
        print("enable_overhang_speed", new ConfigOptionBool(false));
        print("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
        print("wall_loops", new ConfigOptionInt(1));
        print("alternate_extra_wall", new ConfigOptionBool(false));
        print("top_shell_layers", new ConfigOptionInt(0));
        print("bottom_shell_layers", new ConfigOptionInt(1));
        print("sparse_infill_density", new ConfigOptionPercent(0));
        print("detect_thin_wall", new ConfigOptionBool(false));
        print("spiral_mode", new ConfigOptionBool(true));
        print("enable_wrapping_detection", new ConfigOptionBool(false));
        print("precise_z_height", new ConfigOptionBool(false));
        if (resize) print("initial_layer_print_height", new ConfigOptionFloat(layer));
        // steps the filament can't be melted fast enough for all print at the same, slower speed
        double line = cfg.get_abs_value("outer_wall_line_width", nozzle);
        if (line <= 0.) line = cfg.get_abs_value("line_width", nozzle);
        if (line <= 0.) line = nozzle;
        const double mm3_per_mm = Flow((float)line, (float)layer, (float)nozzle).mm3_per_mm() * flow_ratio;
        if (max_flow > 0. && mm3_per_mm > 0. && p.end > max_flow / mm3_per_mm) {
            char text[260];
            snprintf(text, sizeof text, "The steps above %.0f mm/s print no faster than that: this filament's max volumetric speed (%.1f mm³/s) allows no more at this "
                     "line width and layer height. A lower last speed, or a higher limit under Filament, makes every step count.", max_flow / mm3_per_mm, max_flow);
            calib->notes.push_back(text);
        }
        const double height = vfa_base_block_height * ((p.end - p.start) / p.step + 1.) - EPSILON;
        calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig*) {
            ModelObject* mo = add_calib_models(model, "vfa/vfa.drc", true).front();
            mo->name = "vfa_tower";
            // a block of 5 mm for every speed, cut before it is resized
            keep_part(*mo, height, true);
            if (resize) {
                const double xy = nozzle / vfa_base_nozzle_diameter, z = vfa_layers_per_block * layer / vfa_base_block_height;
                if (std::abs(xy - 1.) > EPSILON || std::abs(z - 1.) > EPSILON) mo->scale(xy, xy, z);
                mo->config.set_key_value("layer_height", new ConfigOptionFloat(layer));
            }
            mo->config.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterOnly));
            mo->config.set_key_value("brim_width", new ConfigOptionFloat(3.));
            mo->config.set_key_value("brim_object_gap", new ConfigOptionFloat(0.));
            finish(*mo, now, middle);
        };
    } else if (test == "shaper_freq" || test == "shaper_damp" || test == "cornering") {
        // Plater::calib_input_shaping_freq, calib_input_shaping_damp and Calib_Cornering. All three print a
        // tower as one spiral, as fast and as hard as the printer goes, so that its corners ring.
        const bool cornering = test == "cornering", damping = test == "shaper_damp";
        const auto* flavor_opt = cfg.option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
        const GCodeFlavor flavor = flavor_opt ? flavor_opt->value : gcfMarlinLegacy;
        const bool jd = has_junction_deviation(cfg);
        auto frequencies = [](double from, double to) { return from >= 0. && to <= 500. && from < to; };
        if (cornering) {
            if (p.start < 0. || !(p.end > p.start) || p.end > (jd ? 0.3 : 100.))
                throw range_error(jd ? "a first value of 0 or more, and a last one above it, up to 0.3 mm." : "a first value of 0 or more, and a last one above it, up to 100 mm/s.");
            p.mode = CalibMode::Calib_Cornering;
        } else {
            if (flavor != gcfKlipper && flavor != gcfRepRapFirmware && flavor != gcfMarlinFirmware)
                throw Slic3r::RuntimeError("Input shaping can only be tested on printers with Klipper, RepRapFirmware or Marlin 2 (2.1.2 or later).");
            p.shaper_type = c.value("shaper", std::string("Default"));
            p.freqStartX = c.value("freqX", 0.);
            p.freqStartY = c.value("freqY", 0.);
            if (damping) {
                if (p.start < 0. || p.end > 1. || !(p.end > p.start)) throw range_error("damping from 0 to 1, the first below the last.");
                if (!(p.freqStartX > 0. && p.freqStartX <= 500. && p.freqStartY > 0. && p.freqStartY <= 500.)) throw range_error("a frequency above 0, up to 500 Hz, for each axis.");
                p.mode = CalibMode::Calib_Input_shaping_damp;
            } else {
                p.freqEndX = c.value("freqEndX", 0.);
                p.freqEndY = c.value("freqEndY", 0.);
                // the one damping ratio of the whole tower; 0 leaves the printer's own
                if (p.start < 0. || p.start >= 1.) throw range_error("a damping ratio from 0 to below 1.");
                if (!frequencies(p.freqStartX, p.freqEndX) || !frequencies(p.freqStartY, p.freqEndY)) throw range_error("frequencies from 0 to 500 Hz, the first below the last.");
                p.mode = CalibMode::Calib_Input_shaping_freq;
            }
        }
        p.test_model = std::clamp(c.value("model", 0), 0, cornering ? 2 : 1);

        // a limit the printer's profile keeps, for every nozzle and mode it keeps it for
        auto limit = [&](const char* key, auto&& value) {
            const auto* o = cfg.option<ConfigOptionFloats>(key);
            auto* set = o && !o->values.empty() ? new ConfigOptionFloats(*o) : new ConfigOptionFloats{0.};
            for (double& v : set->values) v = value(v);
            printer(key, set);
        };
        auto corners = [&](double v) { return cornering ? p.end : std::max(v, jd ? 0.25 : flavor == gcfKlipper ? 5. : 10.); };
        if (jd) {
            limit("machine_max_junction_deviation", corners);
            print("default_junction_deviation", new ConfigOptionFloat(0.));
        } else {
            limit("machine_max_jerk_x", corners);
            limit("machine_max_jerk_y", corners);
            print("default_jerk", new ConfigOptionFloat(0.));
        }
        // a filament that sets no pressure advance would print with whatever the printer was left at
        const auto* pa_on = cfg.option<ConfigOptionBools>("enable_pressure_advance");
        if (pa_on && !pa_on->values.empty() && !pa_on->get_at(fi)) {
            filament("enable_pressure_advance", new ConfigOptionBool(true));
            filament("pressure_advance", new ConfigOptionFloat(0.));
            filament("adaptive_pressure_advance", new ConfigOptionBool(false));
        }
        // the shaper is the test's to set; corners are read without one
        printer("input_shaping_emit", new ConfigOptionBool(cornering));
        if (cornering) printer("input_shaping_type", new ConfigOptionEnum<InputShaperType>(InputShaperType::Disable));
        filament("slow_down_layer_time", new ConfigOptionFloat(0.));
        filament("slow_down_min_speed", new ConfigOptionFloat(0.));
        filament("slow_down_for_layer_cooling", new ConfigOptionBool(false));
        if (cornering) filament("filament_max_volumetric_speed", new ConfigOptionFloat(std::max(max_flow, 200.)));
        else {
            // every change of acceleration then tells Klipper to brake as hard as it speeds up
            print("accel_to_decel_enable", new ConfigOptionBool(true));
            print("accel_to_decel_factor", new ConfigOptionPercent(100));
        }
        // the desktop's 0.2 mm, which is no layer for the finest nozzles
        if (test == "shaper_freq") print("layer_height", new ConfigOptionFloat(std::min(0.2, nozzle / 2.)));
        print("enable_overhang_speed", new ConfigOptionBool(false));
        print("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
        print("wall_loops", new ConfigOptionInt(1));
        print("alternate_extra_wall", new ConfigOptionBool(false));
        print("top_shell_layers", new ConfigOptionInt(0));
        print("bottom_shell_layers", new ConfigOptionInt(1));
        print("sparse_infill_density", new ConfigOptionPercent(0));
        print("detect_thin_wall", new ConfigOptionBool(false));
        print("spiral_mode", new ConfigOptionBool(true));
        print("spiral_mode_smooth", new ConfigOptionBool(false));
        print("enable_wrapping_detection", new ConfigOptionBool(false));
        print("bottom_surface_pattern", new ConfigOptionEnum<InfillPattern>(ipRectilinear));
        print("precise_z_height", new ConfigOptionBool(false));
        const double fastest = std::min(at("machine_max_speed_x", 0), at("machine_max_speed_y", 0)), hardest = at("machine_max_acceleration_extruding", 0);
        if (fastest > 0.) print("outer_wall_speed", new ConfigOptionFloat(fastest));
        if (hardest > 0.) {
            print("default_acceleration", new ConfigOptionFloat(hardest));
            print("outer_wall_acceleration", new ConfigOptionFloat(hardest));
        }
        const char* file = p.test_model == 0 ? "input_shaping/ringing_tower.drc" : p.test_model == 1 ? "input_shaping/fast_tower_test.drc" : "cornering/SCV-V2.drc";
        const bool turned = p.test_model == 0;
        const char* name = cornering ? "cornering_test" : damping ? "input_shaping_damping" : "input_shaping_frequency";
        calib->build = [=](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig*) {
            ModelObject* mo = add_calib_models(model, file, true).front();
            mo->name = name;
            // its sloped side towards the belt, which leaves less to hold up
            if (leans && turned) mo->rotate(M_PI, Vec3d::UnitZ());
            mo->config.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterOnly));
            mo->config.set_key_value("brim_width", new ConfigOptionFloat(3.));
            mo->config.set_key_value("brim_object_gap", new ConfigOptionFloat(0.));
            finish(*mo, now, middle);
        };
    } else
        throw Slic3r::RuntimeError("This app doesn't know the calibration test \"" + test + "\"");
    if (leans) {
        // a skirt would be drawn in the first tilted layer, most of which is above the belt
        print("skirt_loops", new ConfigOptionInt(0));
        // the blocks of the temperature test lie on the belt as they are
        if (test != "temp")
            calib->build = [self, level = std::move(calib->build)](Model& model, const DynamicPrintConfig& now, const DynamicPrintConfig* one) {
                level(model, now, one);
                for (const ModelObject* mo : model.objects) self->tall = std::max(self->tall, mo->instance_bounding_box(0).max.z());
                lean_on_belt(model, now);
            };
    }
    return calib;
}

// ---------------------------------------------------------------- a sliced plate for a Bambu Lab printer
// Bambu's own code for a filament ("GFL99"), which its printers and spools go by; Orca gives them
// other codes and keeps a table of which is which. A filament that isn't in it goes by its own.
std::string bambu_filament_code(const std::string& id)
{
    static std::map<std::string, std::string> table;
    static bool read = false;
    if (!read) {
        read = true;
        try {
            boost::nowide::ifstream file(resources_dir() + "/printers/bambu_filament_ids.json");
            const json doc = json::parse(file);
            for (const auto& [orca, row] : doc.at("filaments").items()) table[orca] = row.at("bambu_id").get<std::string>();
        } catch (const std::exception& e) { LOGE("Bambu's filament codes: %s", e.what()); }
    }
    auto it = table.find(id);
    return it == table.end() ? id : it->second;
}

// Where the first layer of everything on the plate lies, as the desktop tells such a printer.
PlateBBoxData first_layer_places(const Print& print, const GCodeProcessorResult& gres)
{
    PlateBBoxData out;
    out.is_seq_print     = print.config().print_sequence.value == PrintSequence::ByObject;
    out.first_extruder   = print.get_tool_ordering().first_extruder();
    out.bed_type         = bed_type_to_gcode_string(print.config().curr_bed_type.value);
    out.first_layer_time = gres.initial_layer_time;
    out.nozzle_diameter  = float(print.config().nozzle_diameter.get_at(out.first_extruder));
    BoundingBoxf all;
    BBoxData one;
    for (const PrintObject* obj : print.objects()) {
        const auto bb = unscaled(const_cast<PrintObject*>(obj)->get_first_layer_bbox(one.area, one.layer_height, one.name));
        all.merge(bb);
        one.area *= SCALING_FACTOR * SCALING_FACTOR;
        one.id   = obj->id().id;
        one.bbox = {bb.min.x(), bb.min.y(), bb.max.x(), bb.max.y()};
        out.bbox_objs.push_back(one);
    }
    if (print.has_wipe_tower())
        if (const auto corners = print.first_layer_wipe_tower_corners(); corners.size() > 2) {
            const auto bb = unscaled(BoundingBox(corners[0], corners[2]));
            all.merge(bb);
            one.name = "wipe_tower"; one.id = 1000;
            one.bbox = {bb.min.x(), bb.min.y(), bb.max.x(), bb.max.y()};
            out.bbox_objs.push_back(one);
        }
    out.bbox_all = {all.min.x(), all.min.y(), all.max.x(), all.max.y()};
    return out;
}

struct UnreachableError : public Slic3r::RuntimeError { using Slic3r::RuntimeError::RuntimeError; };

// Of several nozzles each has a part of the plate, or a height, that it can't get to. What was given to one that can't
// print it only shows in the finished G-code, and the desktop doesn't let that be printed or saved either. Empty when
// every nozzle gets everywhere it has to.
std::string out_of_reach(const Model& model, const GCodeProcessorResult& gres, bool bbl)
{
    std::string text;
    auto say = [&](const std::map<int, std::vector<std::pair<int, int>>>& infos, const char* where) {
        for (const auto& [nozzle, found] : infos)
            for (const auto& [filament, label] : found) {
                std::string what = "the prime tower";
                for (const ModelObject* o : model.objects)
                    for (const ModelInstance* i : o->instances)
                        if ((int)i->get_labeled_id() == label) what = "\"" + o->name + "\"";
                const std::string name = !bbl ? "nozzle " + std::to_string(nozzle + 1) : nozzle == 0 ? "the left nozzle" : "the right nozzle";
                const std::string line = "Filament " + std::to_string(filament + 1) + " prints with " + name + ", which " + where + " " + what + ".";
                if (text.find(line) == std::string::npos) text += (text.empty() ? "" : "\n") + line;
            }
    };
    if (gres.gcode_check_result.error_code & 1) say(gres.gcode_check_result.print_area_error_infos, "can't reach all of");
    if (gres.gcode_check_result.error_code & 2) say(gres.gcode_check_result.print_height_error_infos, "can't go as high as");
    return text;
}

// Bambu Lab printers take a sliced plate as a package (".gcode.3mf") that says beside the G-code
// what is in it: the filaments, the objects, the time, the pictures. All of that is known only while
// the plate is sliced, so it is written then, with an empty G-code: the app puts the real one in, and
// its checksum, when the plate is sent or shared, and a plate that never is costs nothing.
void write_package(const std::string& path, Model& model, const Print& print, GCodeProcessorResult& gres, const Setup& setup)
{
    struct Scratch {
        Model& model; std::string stub;
        ~Scratch() {
            boost::system::error_code ec;
            fs::remove(stub, ec);
            try { model.remove_backup_path_if_exist(); } catch (...) {}
        }
    } scratch{model, path + ".stub"};
    model.set_backup_path(path + ".work");
    { std::ofstream stub(scratch.stub); stub << ";\n"; }

    DynamicPrintConfig config = setup.for_print;
    for (const char* key : {"print_host", "print_host_webui", "printhost_apikey", "printhost_cafile", "printhost_user", "printhost_password", "printhost_port"})
        config.erase(key);

    PlateData plate;
    plate.plate_index = 0;
    for (size_t o = 0; o < model.objects.size(); ++o)
        for (size_t i = 0; i < model.objects[o]->instances.size(); ++i) plate.objects_and_instances.emplace_back(int(o), int(i));
    plate.gcode_file       = scratch.stub;
    plate.is_sliced_valid  = true;
    plate.gcode_prediction = std::to_string(int(gres.print_statistics.modes[size_t(PrintEstimatedStatistics::ETimeMode::Normal)].time));
    char grams[32];
    snprintf(grams, sizeof grams, "%.2f", print.print_statistics().total_weight);
    plate.gcode_weight            = grams;
    plate.first_layer_time        = std::to_string(gres.initial_layer_time);
    plate.toolpath_outside        = gres.toolpath_outside;
    plate.timelapse_warning_code  = gres.timelapse_warning_code;
    plate.is_label_object_enabled = gres.label_object_enabled;
    plate.is_support_used         = print.is_support_used();
    plate.limit_filament_maps     = gres.limit_filament_maps;
    plate.layer_filaments         = gres.layer_filaments;
    plate.filament_change_sequence = gres.filament_change_sequence;
    plate.nozzle_change_sequence  = gres.nozzle_change_sequence;
    plate.optimal_assignment      = gres.optimal_assignment;
    plate.filament_maps           = print.get_filament_maps();
    const std::string model_name  = text_of(config, "printer_model");
    for (const auto& vendor : g_bundle->vendors)
        for (const auto& m : vendor.second.models)
            if (m.name == model_name) plate.printer_model_id = m.model_id;
    if (const auto* o = config.option<ConfigOptionFloats>("nozzle_diameter")) plate.nozzle_diameters = o->serialize();

    PlateBBoxData places = first_layer_places(print, gres);
    const std::vector<std::string> ids = texts_of(config, "filament_ids"), colours = texts_of(config, "filament_colour");
    plate.parse_filament_info(&gres);
    for (FilamentInfo& f : plate.slice_filaments_info) {
        std::string shown;
        f.type        = config.get_filament_type(shown, f.id);
        f.filament_id = size_t(f.id) < ids.size() ? bambu_filament_code(ids[f.id]) : std::string();
        f.color       = size_t(f.id) < colours.size() ? colours[f.id] : std::string("#FFFFFF");
        places.filament_ids.push_back(f.id);
        places.filament_colors.push_back(f.color);
    }

    std::vector<Rgba> paints;
    for (const std::string& c : colours) paints.push_back(parse_colour(c));
    ThumbnailData picture = draw_picture(picture_meshes(model, paints), 512, 512);
    if (picture.is_valid()) plate.plate_thumbnail = picture;

    StoreParams params;
    params.path   = path.c_str();
    params.model  = &model;
    params.config = &config;
    params.plate_data_list.push_back(&plate);
    params.export_plate_idx = 0;
    params.thumbnail_data.push_back(&picture);
    params.no_light_thumbnail_data.push_back(&picture);
    params.id_bboxes.push_back(&places);
    params.strategy = SaveStrategy::Silence | SaveStrategy::SkipModel | SaveStrategy::WithGcode | SaveStrategy::SkipAuxiliary | SaveStrategy::Zip64;
    if (!store_bbs_3mf(params) || !fs::exists(path)) throw Slic3r::RuntimeError("the package couldn't be written");
}

// What Print::validate() refused, with enough to let the app offer the way out.
struct ValidationError : std::runtime_error {
    StringExceptionType type;
    std::string key;
    explicit ValidationError(const StringObjectException& e) : std::runtime_error(e.string), type(e.type), key(e.opt_key) {}
};

FN(slice)(JNIEnv* env, jobject, jstring jreq, jobject listener)
{
    std::lock_guard<std::mutex> lk(g_mutex);
    JniProgress progress{env->NewGlobalRef(listener), nullptr};
    progress.method = env->GetMethodID(env->GetObjectClass(listener), "onProgress", "(ILjava/lang/String;)V");
    json result, tower_box;
    try {
        json req = json::parse(jstr(env, jreq));
        // A calibration test in place of the plate: its settings go into the request first.
        std::unique_ptr<Calibration> calib;
        std::unique_ptr<Setup> one;
        if (req.contains("calib") && req["calib"].is_object()) {
            calib = plan_calibration(req);
            if (calib->one_filament) {
                json alone = req;
                alone["filaments"] = json::array({req["filaments"][calib->filament]});
                alone.erase("flushEdits");
                one = std::make_unique<Setup>(build_config(alone));
            }
        }
        Setup setup = build_config(req);
        DynamicPrintConfig& config = setup.config;
        const size_t n = setup.filaments;

        progress(1, "Loading models");
        Model model;
        double calib_height = 0.;   // how tall the test stands: what a height read off the print is measured against
        if (calib) {
            calib->build(model, config, one ? &one->config : nullptr);
            for (const ModelObject* mo : model.objects) calib_height = std::max(calib_height, mo->instance_bounding_box(0).max.z());
            if (calib->tall > 0.) calib_height = calib->tall;
        } else {
            FileCache files;
            for (auto& o : req["objects"]) add_plate_object(model, o, n, files, config.opt_float("layer_height"));
        }
        if (model.objects.empty()) throw Slic3r::RuntimeError("No printable objects");

        Print print;
        g_print = &print;
        print.is_BBL_printer() = is_bbl(config);
        print.set_plate_origin(Vec3d::Zero());
        print.set_status_callback([&](const PrintBase::SlicingStatus& st) { progress(st.percent, st.text); });
        // The desktop's "Remove mixed temperature restriction" preference: filaments whose nozzle
        // temperatures don't suit each other then only raise a warning.
        print.set_check_multi_filaments_compatibility(!req.value("mixTemps", false));
        Model::setExtruderParams(config, (int)n);
        if (calib) print.set_calib_params(calib->params);
        print.apply(model, setup.for_print);

        // Variable layer height needs the slicing parameters of the applied print (the desktop edits
        // the profile after an apply too), so the profiles go in with a second apply.
        bool profiles = false;
        for (size_t i = 0; !calib && i < model.objects.size() && i < req["objects"].size(); ++i) {
            const json& o = req["objects"][i];
            if (!o.contains("layers") || !o["layers"].is_object()) continue;
            std::vector<double> profile = variable_profile(config, *model.objects[i], print.shrinkage_compensation(), o["layers"]);
            if (profile.empty()) continue;
            model.objects[i]->layer_height_profile.set(std::move(profile));
            profiles = true;
        }
        if (profiles) print.apply(model, setup.for_print);
        Model::setPrintSpeedTable(config, print.config());

        std::vector<StringObjectException> warnings;
        StringObjectException verr = print.validate(&warnings);
        if (!verr.string.empty()) throw ValidationError(verr);
        if (print.empty()) throw Slic3r::RuntimeError("Nothing to slice: is the model inside the build plate?");

        GCodeProcessorResult gres;
        std::string path, package;
        try {
            print.process();
            progress(90, "Generating G-code");
            // the plate's picture goes into the file where the printer's profile asks for one
            std::vector<Rgba> picture_colours;
            for (const std::string& c : texts_of(config, "filament_colour")) picture_colours.push_back(parse_colour(c));
            std::vector<PictureMesh> picture;
            bool picture_ready = false;
            ThumbnailsGeneratorCallback pictures = [&](const ThumbnailsParams& asked) {
                if (!picture_ready) { picture = picture_meshes(model, picture_colours); picture_ready = true; }
                ThumbnailsList list;
                for (const Vec2d& size : asked.sizes) list.push_back(draw_picture(picture, unsigned(std::max(0., size.x())), unsigned(std::max(0., size.y()))));
                return list;
            };
            path = print.export_gcode(req["output"].get<std::string>(), &gres, pictures);
            // Without its package a plate can still be saved and shared as G-code: failing at it is no reason to lose the slice.
            if (req.contains("package") && is_bbl(config)) try {
                package = req["package"].get<std::string>();
                write_package(package, model, print, gres, setup);
            } catch (const std::exception& e) { LOGE("package: %s", e.what()); package.clear(); }
        } catch (const SlicingErrors& e) {
            // Its own text is just "Errors": what went wrong is said per object, and models that
            // share a name and a fault say it once.
            std::istringstream lines(print.slicing_errors_message(e));
            std::string detail, line;
            std::set<std::string> said;
            while (std::getline(lines, line))
                if (!line.empty() && said.insert(line).second) detail += (detail.empty() ? "" : "\n") + line;
            throw Slic3r::RuntimeError(detail.empty() ? std::string("The plate can't be sliced with these settings") : detail);
        } catch (const SlicingError& e) {
            // The prime tower was planned by an estimate, and what was built reaches past the edge of the plate. How far
            // it goes on each side of its position is known now, so the app can put it where it fits.
            const auto& mesh = print.wipe_tower_data().wipe_tower_mesh_data;
            if (mesh && std::string(e.what()).find("Prime tower is partially outside") != std::string::npos) {
                Polygon foot = mesh->bottom;
                foot.rotate(Geometry::deg2rad(print.config().wipe_tower_rotation_angle.value));
                const BoundingBox bb = get_extents(foot);
                tower_box = {unscaled(bb.min.x()), unscaled(bb.min.y()), unscaled(bb.max.x()), unscaled(bb.max.y())};
            }
            throw;
        }
        g_print = nullptr;
        const std::string reach = out_of_reach(model, gres, is_bbl(config));
        if (!reach.empty()) throw UnreachableError(reach);

        const PrintStatistics& ps = print.print_statistics();
        json w = json::array();
        if (calib) for (const std::string& note : calib->notes) w.push_back(note);
        for (auto& x : warnings) w.push_back(x.string);
        // the desktop finds these in the finished G-code, too, and says them over the preview
        if (gres.gcode_check_result.error_code & (1 << 2)) w.push_back("Some of this print is outside the build plate.");
        if (gres.gcode_check_result.error_code & (1 << 3)) w.push_back("Some of this print is higher than the printer can print.");
        // no bed temperature means so only where the plate can be chosen: elsewhere it can be a bed that isn't heated
        if (is_bbl(config) || (config.has("support_multi_bed_types") && config.opt_bool("support_multi_bed_types")))
            for (int f : gres.filament_printable_reuslt.conflict_filament)
                w.push_back("Filament " + std::to_string(f + 1) + " can't be printed directly on the " + gres.filament_printable_reuslt.plate_name + ".");
        // whether the seam shapes did what they are for comes out while the G-code is written, in the desktop's words for them
        for (const auto& x : print.step_state_with_warnings(psGCodeExport).warnings)
            if (x.current && x.message_id == (int)PrintStateBase::SlicingPreciseSeamWarning)
                w.push_back(boost::replace_all_copy(boost::replace_all_copy(x.message, "Precise Seam", "Seam shapes"), "modifier", "shape"));
        char grams[32];
        snprintf(grams, sizeof grams, "%.2f", ps.total_weight);

        // What each filament slot uses, in mm³ of filament: all of it, and the part that went into
        // the prime tower and into purging.
        json usage = json::array();
        const auto& est = gres.print_statistics;
        for (size_t i = 0; i < n; ++i) {
            auto vol = [&](const std::map<size_t, double>& m) { auto it = m.find(i); return it == m.end() ? 0. : it->second; };
            const double total   = vol(est.total_volumes_per_extruder);
            const double density = i < gres.filament_densities.size() ? gres.filament_densities[i] : 0.;
            const double dia     = i < gres.filament_diameters.size() ? gres.filament_diameters[i] : 1.75;
            usage.push_back({{"mm3", total}, {"g", total * density * 0.001}, {"m", dia > 0 ? total / (PI * dia * dia / 4) / 1000. : 0.},
                             {"tower", vol(est.wipe_tower_volumes_per_extruder)}, {"flush", vol(est.flush_per_filament)},
                             {"support", vol(est.support_volumes_per_extruder)}});
        }
        // which nozzle printed it, on a printer that shares its filaments out among several
        if (print.is_BBL_printer() && setup.nozzles > 1) {
            const std::vector<int> map = print.get_filament_maps();
            for (size_t i = 0; i < n && i < map.size(); ++i) usage[i]["nozzle"] = map[i];
        }
        json tower = nullptr;
        if (print.has_wipe_tower()) {
            const WipeTowerData& wt = print.wipe_tower_data();
            if (wt.depth > 0 && !wt.tool_changes.empty())
                tower = {{"x", print.config().wipe_tower_x.get_at(0)}, {"y", print.config().wipe_tower_y.get_at(0)},
                         {"w", wt.width}, {"d", wt.depth}, {"brim", wt.brim_width}, {"h", wt.height}};
        }
        result = json{{"ok", true}, {"gcode", path}, {"printTime", ps.estimated_normal_print_time}, {"filamentGrams", grams},
                      {"filamentMm", ps.total_used_filament}, {"warnings", w}, {"filaments", usage}, {"tower", tower},
                      {"toolChanges", ps.total_toolchanges}};
        if (calib) result["calibHeight"] = calib_height;
        if (calib && calib->batch.size() > 1) {
            result["part"] = calib->part; result["parts"] = calib->parts; result["perPlate"] = calib->per_plate;
            result["patterns"] = json::array();
            for (const auto& b : calib->batch) result["patterns"].push_back({{"speed", b.speed}, {"accel", b.accel}, {"flow", b.flow}});
        }
        if (!package.empty()) result["package"] = package;
        progress(100, "Done");
    } catch (const CanceledException&) {
        g_print = nullptr;
        result = err("Slicing cancelled");
    } catch (const UnreachableError& e) {
        g_print = nullptr;
        LOGE("slice: refused: %s", e.what());
        result = err(e.what());
        result["kind"] = "reach";
    } catch (const ValidationError& e) {
        g_print = nullptr;
        LOGE("slice: refused: %s", e.what());
        result = err(e.what());
        result["kind"] = e.type == STRING_EXCEPT_FILAMENTS_DIFFERENT_TEMP ? "mixed_temps" : "validation";
        if (!e.key.empty()) result["key"] = e.key;
    } catch (const std::exception& e) {
        g_print = nullptr;
        LOGE("slice: %s", e.what());
        result = err(e.what());
        if (!tower_box.is_null()) { result["kind"] = "tower"; result["box"] = tower_box; }
    }
    env->DeleteGlobalRef(progress.listener);
    // The print and its G-code records are gone by here. The allocator would keep their pages for a
    // while; the preview is about to ask for its own, so they go back to the phone now.
#ifdef M_PURGE
    mallopt(M_PURGE, 0);
#endif
    return out(env, result);
}

// What the calibration page says about the printer and the filament under test before a test is
// made, and what a result is worked out from: the settings of a slice request plus {slot} (from 1).
FN(calibInfo)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        const json req = json::parse(jstr(env, jreq));
        const Setup setup = build_config(req);
        const DynamicPrintConfig& cfg = setup.config;
        const size_t fi = (size_t)std::clamp(req.value("slot", 1), 1, (int)setup.filaments) - 1;
        const size_t ni = std::min(fi, (size_t)setup.nozzles - 1);
        auto real  = [&](const char* key, size_t i) { const auto* o = cfg.option<ConfigOptionFloats>(key); return o && !o->values.empty() ? o->get_at(i) : 0.; };
        auto whole = [&](const char* key, size_t i) { const auto* o = cfg.option<ConfigOptionInts>(key); return o && !o->values.empty() ? o->get_at(i) : 0; };
        std::string type;
        if (const auto* o = cfg.option<ConfigOptionStrings>("filament_type"); o && !o->values.empty()) type = o->get_at(fi);
        bool pa_on = false;
        if (const auto* o = cfg.option<ConfigOptionBools>("enable_pressure_advance"); o && !o->values.empty()) pa_on = o->get_at(fi);
        bool bowden = false;
        if (const auto* o = cfg.option<ConfigOptionEnumsGeneric>("extruder_type"); o && !o->values.empty()) bowden = o->get_at(ni) == (int)etBowden;
        // a filament may bring a retraction length of its own; the printer's holds otherwise
        double retraction = real("retraction_length", ni);
        if (const auto* o = cfg.option<ConfigOptionFloatsNullable>("filament_retraction_length"); o && fi < o->values.size() && !o->is_nil(fi)) retraction = o->values[fi];
        const BoundingBoxf bed = plate_of(cfg);
        bool adaptive = false;
        if (const auto* o = cfg.option<ConfigOptionBools>("adaptive_pressure_advance"); o && !o->values.empty()) adaptive = o->get_at(fi);
        // what a batch of pressure advance patterns starts from: the speeds and accelerations the process prints
        // with, and the plastic a pattern's line takes per mm/s
        const double nozzle  = real("nozzle_diameter", ni) > 0. ? real("nozzle_diameter", ni) : 0.4;
        const double pa_flow = Flow(float(nozzle * 1.125), float(cfg.opt_float("layer_height")), float(nozzle)).mm3_per_mm() * (real("filament_flow_ratio", fi) > 0. ? real("filament_flow_ratio", fi) : 1.);
        auto each = [&](std::initializer_list<const char*> keys) {
            json v = json::array();
            for (const char* key : keys) if (cfg.has(key)) v.push_back(cfg.get_abs_value_at(key, ni));
            return v;
        };
        const json speeds = each({"outer_wall_speed", "inner_wall_speed", "sparse_infill_speed", "internal_solid_infill_speed"});
        const json accels = each({"outer_wall_acceleration", "inner_wall_acceleration", "default_acceleration"});
        // how the printer moves: what the input shaping and cornering tests are about
        auto said = [&](const char* key) { return cfg.has(key) ? cfg.opt_serialize(key) : std::string(); };
        auto one  = [&](const char* key) { return cfg.has(key) ? cfg.opt_float(key) : 0.; };
        auto flag = [&](const char* key) { return cfg.has(key) && cfg.opt_bool(key); };
        const auto* jerks = cfg.option<ConfigOptionFloats>("machine_max_jerk_x");
        const auto* jds   = cfg.option<ConfigOptionFloats>("machine_max_junction_deviation");
        const json motion{{"flavor", said("gcode_flavor")}, {"bbl", is_bbl(cfg)}, {"jd", has_junction_deviation(cfg)},
                          {"maxJerk", std::min(real("machine_max_jerk_x", 0), real("machine_max_jerk_y", 0))}, {"maxJd", real("machine_max_junction_deviation", 0)},
                          // how many values the profile keeps for a limit: an edit has to have as many
                          {"jerks", jerks ? jerks->values.size() : 1}, {"jds", jds ? jds->values.size() : 1},
                          {"jerk", cfg.has("default_jerk") ? cfg.get_abs_value_at("default_jerk", ni) : 0.}, {"emitLimits", flag("emit_machine_limits_to_gcode")},
                          {"speed", std::min(real("machine_max_speed_x", 0), real("machine_max_speed_y", 0))}, {"accel", real("machine_max_acceleration_extruding", 0)},
                          {"shaperOn", flag("input_shaping_emit")}, {"shaper", said("input_shaping_type")},
                          {"freqX", one("input_shaping_freq_x")}, {"freqY", one("input_shaping_freq_y")},
                          {"dampX", one("input_shaping_damp_x")}, {"dampY", one("input_shaping_damp_y")},
                          // as an edit is written, so that a line can be added to it
                          {"startGcode", said("machine_start_gcode")}};
        return out(env, json{{"ok", true}, {"nozzle", real("nozzle_diameter", ni)}, {"layer", cfg.opt_float("layer_height")},
                             {"belt", cfg.has("belt_printer") && cfg.opt_bool("belt_printer")}, {"bowden", bowden},
                             {"bedW", bed.size().x()}, {"bedD", bed.size().y()}, {"bedH", cfg.has("printable_height") ? cfg.opt_float("printable_height") : 250.},
                             {"type", type}, {"temp", whole("nozzle_temperature", fi)},
                             {"tempLow", whole("nozzle_temperature_range_low", fi)}, {"tempHigh", whole("nozzle_temperature_range_high", fi)},
                             {"flow", real("filament_flow_ratio", fi)}, {"maxFlow", real("filament_max_volumetric_speed", fi)},
                             {"pa", real("pressure_advance", fi)}, {"paOn", pa_on}, {"retraction", retraction},
                             {"adaptive", adaptive}, {"paFlow", pa_flow}, {"speeds", speeds}, {"accels", accels}, {"motion", motion}});
    } catch (const std::exception& e) {
        LOGE("calibInfo: %s", e.what());
        return out(env, err(e.what()));
    }
}

// What the plate needs to know before slicing: is a prime tower printed and how big, and the purge
// volumes Orca works out from the colours (before the user's own). Request: the slice request with
// objects reduced to [{filaments:[slot…], h, config?:{}, scopes?:[{}…]}]: `config` are the settings
// the model has of its own, `scopes` those of its parts, modifiers and height ranges, any of which
// may send supports, a kind of line or a modifier's share of the model to another filament.
FN(plateInfo)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        json req = json::parse(jstr(env, jreq));
        Setup setup = build_config(req);
        const DynamicPrintConfig& config = setup.config;
        const size_t n = setup.filaments;

        std::vector<unsigned int> used;
        auto add = [&](int slot) { if (slot >= 1 && slot <= (int)n) used.push_back(slot - 1); };
        double max_h = 0;
        int objects = 0;
        if (req.contains("objects"))
            for (auto& o : req["objects"]) {
                // a model can print with several: its own, those of its parts and of what is painted on it
                if (o.contains("filaments") && o["filaments"].is_array())
                    for (auto& f : o["filaments"]) add(std::clamp(f.get<int>(), 1, (int)n));
                else
                    add(std::clamp(o.value("filament", 1), 1, (int)n));
                max_h = std::max(max_h, o.value("h", 0.));
                ++objects;
                // the filaments its own settings name
                const json own = o.contains("config") && o["config"].is_object() ? o["config"] : json::object();
                auto number = [](const json& scope, const char* key) { return scope.contains(key) && scope[key].is_string() ? atoi(scope[key].get<std::string>().c_str()) : -1; };
                auto own_or = [&](const char* key, int otherwise) { const int v = number(own, key); return v >= 0 ? v : otherwise; };
                if (own_or("enable_support", config.opt_bool("enable_support")) > 0 || own_or("raft_layers", config.opt_int("raft_layers")) > 0) {
                    add(own_or("support_filament", config.opt_int("support_filament")));
                    add(own_or("support_interface_filament", config.opt_int("support_interface_filament")));
                }
                std::vector<json> scopes{own};
                if (o.contains("scopes") && o["scopes"].is_array())
                    for (auto& scope : o["scopes"]) if (scope.is_object()) scopes.push_back(scope);
                for (const json& scope : scopes)
                    for (const char* key : {"extruder", "outer_wall_filament_id", "inner_wall_filament_id", "sparse_infill_filament_id",
                                            "internal_solid_filament_id", "top_surface_filament_id", "bottom_surface_filament_id"})
                        add(number(scope, key));
            }
        if (config.opt_bool("enable_support") || config.opt_int("raft_layers") > 0) {
            add(config.opt_int("support_filament"));
            add(config.opt_int("support_interface_filament"));
        }
        for (const char* key : {"outer_wall_filament_id", "inner_wall_filament_id", "sparse_infill_filament_id",
                                "internal_solid_filament_id", "top_surface_filament_id", "bottom_surface_filament_id"})
            if (auto* o = config.option<ConfigOptionInt>(key)) add(o->value);
        sort_remove_duplicates(used);

        json tower = {{"printed", false}};
        if (n > 1 && objects > 0 && !config.opt_bool("spiral_mode")
            && prime_tower_is_printed(config, config.opt_enum<PrintSequence>("print_sequence"), (int)used.size(), objects, false)) {
            const WipeTowerFootprint fp = estimate_wipe_tower_footprint(config, resolve_wipe_tower_type(config), used,
                                                                        config.opt_float("layer_height"), max_h);
            if (fp.depth > 0)
                tower = {{"printed", true}, {"w", fp.width}, {"d", fp.depth}, {"brim", fp.brim_width}, {"h", fp.height}};
        }
        return out(env, json{{"ok", true}, {"tower", tower}, {"flush", setup.auto_flush}, {"used", used}, {"nozzles", setup.nozzles}});
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

// The variable layer height an object would get from a recipe, for the graph in the app.
// Request: the slice request with one entry in `objects` carrying `layers`.
FN(layerProfile)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        json req = json::parse(jstr(env, jreq));
        Setup setup = build_config(req);
        const DynamicPrintConfig& config = setup.config;
        const json& o = req.at("objects").at(0);

        Model model;
        FileCache files;
        ModelObject* mo = add_plate_object(model, o, setup.filaments, files, config.opt_float("layer_height"));
        Print print;
        print.is_BBL_printer() = is_bbl(config);
        print.set_plate_origin(Vec3d::Zero());
        Model::setExtruderParams(config, (int)setup.filaments);
        print.apply(model, setup.for_print);

        SlicingParameters sp;
        std::vector<double> profile = variable_profile(config, *mo, print.shrinkage_compensation(), o.value("layers", json::object()), &sp);
        const bool precise = config.has("precise_z_height") && config.opt_bool("precise_z_height");
        const size_t count = generate_object_layers(sp, profile, precise).size() / 2;
        const size_t plain = generate_object_layers(sp, layer_height_profile_from_ranges(sp, {}), precise).size() / 2;
        return out(env, json{{"ok", true}, {"profile", profile}, {"layers", count}, {"plainLayers", plain},
                             {"firstHeight", sp.first_object_layer_height_fixed() ? sp.first_object_layer_height : 0.}, {"minHeight", sp.min_layer_height}, {"maxHeight", sp.max_layer_height}, {"layerHeight", sp.layer_height},
                             {"height", sp.object_print_z_uncompensated_height()}});
    } catch (const std::exception& e) {
        LOGE("layerProfile: %s", e.what());
        return out(env, err(e.what()));
    }
}

// ---------------------------------------------------------------- projects

// An object of a request, and where the plate it stands on begins among the plates of a project.
struct Standing {
    const json* object;
    Vec3d       plate_origin;
};

// The objects of a request as the model a slice starts from: each where it stands with what it has
// of its own, and the layer heights of those that follow a recipe, worked out the way a slice works
// them out.
void plate_model(Model& model, const std::vector<Standing>& objects, const Setup& setup)
{
    const DynamicPrintConfig& config = setup.config;
    const size_t first = model.objects.size();
    {
        FileCache files;
        for (const Standing& st : objects) {
            ModelObject* mo = add_plate_object(model, *st.object, setup.filaments, files, config.opt_float("layer_height"));
            if (!st.plate_origin.isZero())
                for (ModelInstance* instance : mo->instances) instance->set_offset(instance->get_offset() + st.plate_origin);
        }
    }
    auto recipe_of = [&](size_t i) -> const json* {
        const json& o = *objects[i].object;
        return o.contains("layers") && o["layers"].is_object() ? &o["layers"] : nullptr;
    };
    bool recipes = false;
    for (size_t i = 0; i < objects.size() && first + i < model.objects.size(); ++i) recipes |= recipe_of(i) != nullptr;
    if (!recipes) return;
    // the recipe needs the slicing parameters of an applied print, as in a slice
    Print print;
    print.is_BBL_printer() = is_bbl(config);
    print.set_plate_origin(Vec3d::Zero());
    Model::setExtruderParams(config, (int)setup.filaments);
    print.apply(model, setup.for_print);
    for (size_t i = 0; i < objects.size() && first + i < model.objects.size(); ++i) {
        const json* recipe = recipe_of(i);
        if (!recipe) continue;
        std::vector<double> profile = variable_profile(config, *model.objects[first + i], print.shrinkage_compensation(), *recipe);
        if (!profile.empty()) model.objects[first + i]->layer_height_profile.set(std::move(profile));
    }
}

// Where plate `index` of `count` begins: the desktop lays the plates of a project out in a grid,
// a fifth of a plate apart, rows going down, as many columns as the square of them needs
// (PartPlateList::compute_origin; it takes the size of the plate in whole millimetres).
Vec3d plate_origin(const BoundingBoxf& bed, int index, int count)
{
    const double root = std::sqrt((double)std::max(1, count));
    const int cols = root > std::round(root) ? (int)std::round(root) + 1 : (int)std::round(root);
    const double w = std::floor(bed.size().x() + 1e-6), d = std::floor(bed.size().y() + 1e-6);
    return Vec3d((index % cols) * w * 1.2, -(index / cols) * d * 1.2, 0.);
}

// With several filaments their edits go onto the assembled settings (see build_config), so the
// list Orca keeps of what each filament changes on its preset doesn't have them. Whoever reads a
// project puts the preset's own value back for everything such a list leaves out, once the list
// names anything at all: the edited settings are added to it here.
void note_slot_edits(DynamicPrintConfig& project, const json& req, size_t n)
{
    if (n < 2 || !req.contains("filaments")) return;
    std::vector<std::string> lists;
    if (const auto* have = project.option<ConfigOptionStrings>("different_settings_to_system")) lists = have->values;
    lists.resize(n + 2);   // the process, each filament, the printer
    bool any = false;
    for (size_t i = 0; i < n && i < req["filaments"].size(); ++i) {
        const json& f = req["filaments"][i];
        if (!f.contains("overrides") || !f["overrides"].is_object() || f["overrides"].empty()) continue;
        std::vector<std::string> keys;
        unescape_strings_cstyle(lists[i + 1], keys);
        for (auto& [k, v] : f["overrides"].items())
            if (std::find(keys.begin(), keys.end(), k) == keys.end()) keys.push_back(k);
        lists[i + 1] = escape_strings_cstyle(keys);
        any = true;
    }
    if (any) project.set_key_value("different_settings_to_system", new ConfigOptionStrings(lists));
}

// The plates in use as a project file of OrcaSlicer's own kind (3MF), the way the desktop writes
// one with "Save project": the models where they stand with their parts, their paint and what they
// have of their own, each plate with its name and picture, and every setting in use with the edits
// made on the presets. The desktop opens it as a project; any other slicer reads the models out of it.
// Request: the settings of a slice request plus {output, title?} and either `objects` (and `tower`),
// one plate, or plates:[{name?, objects:[…], tower?:{x,y}, config?:{}, locked?}], which the desktop
// finds laid out in its grid; `config` is what a plate prints with in place of the project's settings
// (PLATE_KEYS). Answer: {ok, path, objects, plates}.
FN(saveProject)(JNIEnv* env, jobject, jstring jreq)
{
    json result;
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        json req = json::parse(jstr(env, jreq));
        const std::string output = req.at("output").get<std::string>();
        Setup setup = build_config(req);

        // the plates: the request's list, or the one plate a slice request describes
        json one = json::array();
        if (!(req.contains("plates") && req["plates"].is_array() && !req["plates"].empty())) {
            json plate = {{"objects", req.contains("objects") ? req["objects"] : json::array()}};
            if (req.contains("tower")) plate["tower"] = req["tower"];
            one.push_back(std::move(plate));
        }
        const json& plates = one.empty() ? req["plates"] : one;
        const int count = (int)plates.size();
        const BoundingBoxf bed = plate_of(setup.config);

        Model model;
        // The writer keeps its scratch files in a folder that belongs to the model. A model that
        // still has one when it goes hands it to Orca's backup thread, which this app doesn't run:
        // the folder is cleared away here, whatever happens.
        struct Scratch {
            Model& model;
            ~Scratch() { try { model.remove_backup_path_if_exist(); } catch (...) {} }
        } scratch{model};
        std::vector<Standing> standing;
        std::vector<std::pair<size_t, size_t>> span;   // the model numbers of each plate: first, one past the last
        for (int k = 0; k < count; ++k) {
            const json none = json::array();
            const json& objects = plates[k].contains("objects") && plates[k]["objects"].is_array() ? plates[k]["objects"] : none;
            span.emplace_back(standing.size(), standing.size() + objects.size());
            for (const json& o : objects) standing.push_back({&o, plate_origin(bed, k, count)});
        }
        plate_model(model, standing, setup);
        if (model.objects.empty()) throw Slic3r::RuntimeError("There is nothing on the plate to save");
        // A part out of a plain mesh file is called after that file, and the app keeps its copies
        // under a time stamp ("1797554230334_cube20.stl"): the stamp is no part of the name.
        for (ModelObject* o : model.objects)
            for (ModelVolume* v : o->volumes) {
                const size_t digits = v->name.find_first_not_of("0123456789");
                if (digits != std::string::npos && digits >= 10 && v->name[digits] == '_' && digits + 1 < v->name.size())
                    v->name.erase(0, digits + 1);
            }
        model.set_backup_path(output + ".work");
        const std::string title = req.value("title", std::string());
        if (!title.empty()) {
            model.model_info = std::make_shared<ModelInfo>();
            model.model_info->model_name = title;
        }

        // every setting as the desktop stores them: all of them but how the printer is reached
        DynamicPrintConfig project = setup.for_print;
        for (const char* key : {"print_host", "print_host_webui", "printhost_apikey", "printhost_cafile", "printhost_user", "printhost_password", "printhost_port"})
            project.erase(key);
        note_slot_edits(project, req, setup.filaments);
        // the tower has a place on every plate; a plate that hasn't had one yet gets the first one's
        if (count > 1) {
            std::vector<double> xs, ys;
            const auto* x0 = project.option<ConfigOptionFloats>("wipe_tower_x");
            const auto* y0 = project.option<ConfigOptionFloats>("wipe_tower_y");
            double x = x0 && !x0->values.empty() ? x0->values.front() : 15., y = y0 && !y0->values.empty() ? y0->values.front() : 220.;
            bool first = true;
            for (const json& plate : plates)
                if (first && plate.contains("tower") && plate["tower"].is_object()) { x = plate["tower"].value("x", x); y = plate["tower"].value("y", y); first = false; }
            for (const json& plate : plates) {
                const bool own = plate.contains("tower") && plate["tower"].is_object();
                xs.push_back(own ? plate["tower"].value("x", x) : x);
                ys.push_back(own ? plate["tower"].value("y", y) : y);
            }
            project.option<ConfigOptionFloats>("wipe_tower_x", true)->values = xs;
            project.option<ConfigOptionFloats>("wipe_tower_y", true)->values = ys;
        }

        std::vector<Rgba> colours;
        for (const std::string& c : texts_of(setup.config, "filament_colour")) colours.push_back(parse_colour(c));

        std::vector<PlateData> data(count);
        std::vector<ThumbnailData> pictures(count);
        StoreParams params;
        for (int k = 0; k < count; ++k) {
            data[k].plate_index = k;
            data[k].plate_name = plates[k].value("name", std::string());
            data[k].locked = plates[k].value("locked", false);
            if (plates[k].contains("config") && plates[k]["config"].is_object())
                for (const char* key : PLATE_KEYS)
                    if (plates[k]["config"].contains(key) && plates[k]["config"][key].is_string()) {
                        ConfigSubstitutionContext ctx(ForwardCompatibilitySubstitutionRule::EnableSilent);
                        data[k].config.set_deserialize(key, plates[k]["config"][key].get<std::string>(), ctx);
                    }
            for (size_t i = span[k].first; i < span[k].second && i < model.objects.size(); ++i) data[k].objects_and_instances.emplace_back(int(i), 0);
            if (span[k].second > span[k].first)
                pictures[k] = draw_picture(picture_meshes(model, colours, span[k].first, span[k].second), 512, 512);   // the desktop's size
            if (pictures[k].is_valid()) data[k].plate_thumbnail = pictures[k];
            params.plate_data_list.push_back(&data[k]);
            params.thumbnail_data.push_back(&pictures[k]);
        }

        params.path = output.c_str();
        params.model = &model;
        params.config = &project;
        params.strategy = SaveStrategy::Silence | SaveStrategy::SplitModel | SaveStrategy::ShareMesh | SaveStrategy::Zip64;
        boost::system::error_code ec;
        fs::remove(output, ec);
        if (!store_bbs_3mf(params) || !fs::exists(output)) throw Slic3r::RuntimeError("The project file couldn't be written");
        result = json{{"ok", true}, {"path", output}, {"objects", model.objects.size()}, {"plates", count}};
    } catch (const std::exception& e) {
        LOGE("saveProject: %s", e.what());
        result = err(e.what());
    }
#ifdef M_PURGE
    mallopt(M_PURGE, 0);
#endif
    return out(env, result);
}

// The plate's picture as a PNG, `size` pixels square on a clear background: what the list of
// projects shows. Request: {filaments:[{color}…], objects:[…]} as in a slice request; no preset has
// to exist for it, and a model whose file is gone is left out. Null when there is nothing to draw.
extern "C" JNIEXPORT jbyteArray JNICALL Java_app_orcamobile_core_OrcaCore_platePicture(JNIEnv* env, jobject, jstring jreq, jint size)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        json req = json::parse(jstr(env, jreq));
        std::vector<Rgba> colours;
        if (req.contains("filaments") && req["filaments"].is_array())
            for (auto& f : req["filaments"]) colours.push_back(parse_colour(f.value("color", std::string("#F2F2F2"))));
        const size_t n = std::max<size_t>(1, colours.size());
        Model model;
        {
            FileCache files;
            if (req.contains("objects") && req["objects"].is_array())
                for (auto& o : req["objects"]) {
                    const size_t before = model.objects.size();
                    try { add_plate_object(model, o, n, files); }
                    catch (const std::exception&) { while (model.objects.size() > before) model.delete_object(model.objects.size() - 1); }
                }
        }
        if (model.objects.empty() || size <= 0) return nullptr;
        const std::vector<PictureMesh> meshes = picture_meshes(model, colours);
        const ThumbnailData picture = draw_picture(meshes, unsigned(size), unsigned(size));
        if (!picture.is_valid()) return nullptr;
        size_t len = 0;
        // rows from the bottom up, as Orca's own pictures: the encoder turns them over
        void* png = tdefl_write_image_to_png_file_in_memory_ex(picture.pixels.data(), int(picture.width), int(picture.height), 4, &len, MZ_DEFAULT_COMPRESSION, 1);
        if (!png) return nullptr;
        jbyteArray bytes = env->NewByteArray(jsize(len));
        if (bytes) env->SetByteArrayRegion(bytes, 0, jsize(len), reinterpret_cast<const jbyte*>(png));
        mz_free(png);
        return bytes;
    } catch (const std::exception& e) {
        LOGE("platePicture: %s", e.what());
        return nullptr;
    }
}

// ---------------------------------------------------------------- connectors on a cut
//
// Pegs on one cut face with holes for them in the other, or holes in both for dowels printed on their own. The desktop
// adds them as solids and negative volumes that are resolved while slicing; here the cut face itself is made
// again with the holes in it, so each piece stays one closed mesh that can be cut, split, saved and sliced like any
// other. That is exact as long as a connector stands in solid material, which joint_fits checks.
//
// Everything below is in the turned frame of the cut: the plane is level at height z, positions are x, y on it.

constexpr double JOINT_WALL = 0.8;    // what has to be left around a hole, and between two connectors
constexpr double JOINT_FLOOR = 0.6;   // … and past its end
constexpr double JOINT_GAP_END = 0.2; // a hole is this much deeper than its peg, so that the faces meet

struct Joints {
    bool dowel = false, taper = false, snap = false;
    int sides = 48;
    double size = 5, depth = 5, gap = 0.15;   // width across the flats, how far it goes into a piece, room on every side
    std::vector<Vec2d> at;

    double corner() const { return 1. / std::cos(PI / sides); }
    // A snap is a round peg split in two halves that bend together on the way in: half way up they are wider than the mouth
    // of the hole, by `catches`, and the hole has room for that further in.
    double catches() const { return std::clamp(0.08 * size / 2, 0.15, 0.4); }
    double bulge() const { return snap ? gap + catches() : 0.; }
    double slit() const { return std::max(0.3 * size / 2, catches() + 0.15); }   // half of it
    double peg() const { return size / 2 * corner() + bulge(); }       // to the corners, at its widest
    double hole() const { return (size / 2 + gap) * corner() + bulge(); }
    double hole_depth() const { return depth + JOINT_GAP_END; }
    double apart() const { return 2 * hole() + JOINT_WALL; }
    // how wide it still is `h` from the cut face, against its width on it
    double narrowing(double h) const { return taper ? size / 2 * corner() * 0.5 * h / depth : 0.; }
};

static Joints read_joints(const json& j)
{
    Joints n;
    n.dowel = j.value("type", std::string("plug")) == "dowel";
    n.snap = j.value("type", std::string("plug")) == "snap";
    n.taper = !n.dowel && !n.snap && j.value("taper", false);
    const std::string shape = n.snap ? "round" : j.value("shape", std::string("round"));
    n.sides = shape == "square" ? 4 : shape == "hexagon" ? 6 : 48;
    n.size = std::clamp(j.value("size", 5.), 1., 200.);
    n.depth = std::clamp(j.value("depth", 5.), 0.5, 200.);
    n.gap = std::clamp(j.value("gap", 0.15), 0., 2.);
    if (j.contains("points") && j["points"].is_array())
        for (auto& p : j["points"]) n.at.emplace_back(p.at(0).get<double>(), p.at(1).get<double>());
    return n;
}

static std::vector<Vec2d> joint_ring(const Joints& j, const Vec2d& c, double r)
{
    std::vector<Vec2d> ring;
    for (int i = 0; i < j.sides; ++i) {
        const double a = 2 * PI * (i + 0.5) / j.sides;
        ring.emplace_back(c.x() + r * std::cos(a), c.y() + r * std::sin(a));
    }
    return ring;
}

// One column of a connector at c: rings of as many points each, `h` from the cut face, the first one on it.
struct Stem {
    std::vector<std::vector<Vec2d>> rings;
    std::vector<double> h;
};

static std::vector<Stem> joint_stems(const Joints& j, const Vec2d& c, bool peg)
{
    const double depth = peg ? j.depth : j.hole_depth();
    if (!j.snap) {
        const double r = peg ? j.peg() : j.hole();
        return {{{joint_ring(j, c, r), joint_ring(j, c, std::max(0.2, r - j.narrowing(depth)))}, {0., depth}}};
    }
    const double r = j.size / 2 * j.corner();
    if (!peg) return {{{joint_ring(j, c, r + j.gap), joint_ring(j, c, r + j.gap + j.bulge()), joint_ring(j, c, r + j.gap)}, {0., j.depth / 2, depth}}};
    std::vector<Stem> halves;
    for (int side : {1, -1}) {
        Stem half;
        half.h = {0., j.depth / 2, j.depth};
        for (double radius : {r, r + j.bulge(), std::max(0.7 * r, j.slit() + 0.6 * (r - j.slit()))}) {
            const double a = std::acos(j.slit() / radius);
            std::vector<Vec2d> ring;
            for (int i = 0; i <= 20; ++i) {
                const double t = -a + 2 * a * i / 20;
                ring.emplace_back(c.x() + side * radius * std::cos(t), c.y() + side * radius * std::sin(t));
            }
            half.rings.push_back(std::move(ring));
        }
        halves.push_back(std::move(half));
    }
    return halves;
}

// The parts of a model in the turned frame, and their outlines just below and above the plane.
struct CutParts {
    std::vector<indexed_triangle_set> its;
    std::vector<ExPolygons> below, above;
    float z = 0;
    void outline()
    {
        for (auto& m : its) {
            auto s = slice_mesh_ex(m, {z - 0.01f, z + 0.01f});
            below.push_back(std::move(s[0]));
            above.push_back(std::move(s[1]));
        }
    }
};

static double to_outline(const ExPolygons& area, const Point& p)
{
    double best = std::numeric_limits<double>::max();
    for (const ExPolygon& e : area)
        for (const Line& l : to_lines(e)) best = std::min(best, l.distance_to(p));
    return unscaled(best);
}

// The one part that has solid material around p on this side of the plane; -1 when there is none, or two overlap.
static int part_around(const std::vector<ExPolygons>& side, const Vec2d& p, double r)
{
    const Point at = Point::new_scale(p.x(), p.y());
    int found = -1;
    for (size_t i = 0; i < side.size(); ++i) {
        if (side[i].empty()) continue;
        bool in = false;
        for (const ExPolygon& e : side[i]) if (e.contains(at)) { in = true; break; }
        if (in) { if (found >= 0) return -1; found = int(i); }
        if (to_outline(side[i], at) < r) return -1;
    }
    return found;
}

// Whether any surface comes closer than r to the upright axis through c between the heights lo and hi.
static bool surface_near(const indexed_triangle_set& its, const Vec2d& c, double r, double lo, double hi)
{
    for (const Vec3i32& t : its.indices) {
        const Vec3f &a = its.vertices[t[0]], &b = its.vertices[t[1]], &d = its.vertices[t[2]];
        if (std::min({a.z(), b.z(), d.z()}) > hi || std::max({a.z(), b.z(), d.z()}) < lo) continue;
        if (std::min({a.x(), b.x(), d.x()}) > c.x() + r || std::max({a.x(), b.x(), d.x()}) < c.x() - r) continue;
        if (std::min({a.y(), b.y(), d.y()}) > c.y() + r || std::max({a.y(), b.y(), d.y()}) < c.y() - r) continue;
        // the triangle between the two heights, seen from above
        std::vector<Vec3d> poly{a.cast<double>(), b.cast<double>(), d.cast<double>()};
        for (int side = 0; side < 2 && !poly.empty(); ++side) {
            const double h = side == 0 ? lo : hi, s = side == 0 ? 1. : -1.;
            std::vector<Vec3d> cut;
            for (size_t i = 0; i < poly.size(); ++i) {
                const Vec3d &p = poly[i], &q = poly[(i + 1) % poly.size()];
                const double dp = s * (p.z() - h), dq = s * (q.z() - h);
                if (dp >= 0) cut.push_back(p);
                if ((dp > 0 && dq < 0) || (dp < 0 && dq > 0)) cut.push_back(p + (q - p) * (dp / (dp - dq)));
            }
            poly = std::move(cut);
        }
        if (poly.empty()) continue;
        bool left = false, right = false;
        for (size_t i = 0; i < poly.size(); ++i) {
            const Vec2d p = poly[i].head<2>() - c, q = poly[(i + 1) % poly.size()].head<2>() - c, e = q - p;
            const double l = e.squaredNorm();
            const double t01 = l > 0 ? std::clamp(-p.dot(e) / l, 0., 1.) : 0.;
            if ((p + e * t01).norm() < r) return true;
            const double cross = p.x() * q.y() - p.y() * q.x();
            if (cross > 0) left = true;
            if (cross < 0) right = true;
        }
        if (left != right) return true;   // the axis goes through the middle of it
    }
    return false;
}

struct JointPlace { int below = -1, above = -1; };

// Where a connector at p would stand, if there is solid material all round it: its hole may neither come out of the
// model nor meet a cavity in it, however thin.
static bool joint_fits(const CutParts& m, const Joints& j, const Vec2d& p, JointPlace* place = nullptr)
{
    const double r = j.hole() + JOINT_WALL, far = j.hole_depth() + JOINT_FLOOR;
    JointPlace at{part_around(m.below, p, j.dowel ? r : j.peg() + 0.3), part_around(m.above, p, r)};
    if (at.below < 0 || at.above < 0) return false;
    for (const auto& its : m.its) {
        if (surface_near(its, p, r, m.z + 0.02, m.z + far)) return false;
        if (j.dowel && surface_near(its, p, r, m.z - far, m.z - 0.02)) return false;
    }
    if (place) *place = at;
    return true;
}

// `count` places for connectors: as far from each other as the cut face lets them be, not right at its edge when there
// is room, or a single one in its middle.
static std::vector<Vec2d> suggest_joints(const CutParts& m, const Joints& j, size_t count)
{
    const double r = j.hole() + JOINT_WALL, far = j.hole_depth() + JOINT_FLOOR;
    // where there is material at every depth the holes go to; what lies between those depths is checked for each place
    auto solid = [&](const indexed_triangle_set& its, double from, double to) {
        const int n = std::clamp(int(std::ceil(std::abs(to - from) / 0.8)), 1, 24);
        std::vector<float> zs;
        for (int i = 0; i <= (from == to ? 0 : n); ++i) zs.push_back(float(m.z + from + (to - from) * i / n));
        std::sort(zs.begin(), zs.end());
        std::vector<ExPolygons> s = slice_mesh_ex(its, zs);
        ExPolygons all = std::move(s[0]);
        for (size_t i = 1; i < s.size() && !all.empty(); ++i) all = intersection_ex(all, s[i]);
        return all;
    };
    auto grown = [](ExPolygons a, double d) { return offset_ex(a, float(scale_(d))); };
    ExPolygons low, high;
    for (const auto& its : m.its) {
        append(low, grown(j.dowel ? solid(its, -0.01, -far) : solid(its, -0.01, -0.01), -(j.dowel ? r : j.peg() + 0.3)));
        append(high, grown(solid(its, 0.01, far), -r));
    }
    const ExPolygons room = intersection_ex(union_ex(low), union_ex(high));
    if (room.empty() || count == 0) return {};

    double full = 0;
    for (const auto& e : room) full += e.area();
    ExPolygons area = room;
    for (double inset : {2 * j.size, j.size, j.size / 2}) {
        ExPolygons in = grown(room, -inset);
        double a = 0;
        for (const auto& e : in) a += e.area();
        if (a > 0.3 * full) { area = std::move(in); break; }
    }

    auto choose = [&](const ExPolygons& area) {
        const BoundingBox bb = get_extents(area);
        const Point mid = bb.center();
        const double step = std::max<double>(std::max(bb.size().x(), bb.size().y()) / 60., scale_(0.05));
        std::vector<Point> spots;
        const int nx = int(bb.size().x() / 2 / step), ny = int(bb.size().y() / 2 / step);
        for (int iy = -ny; iy <= ny; ++iy)
            for (int ix = -nx; ix <= nx; ++ix) {
                const Point p(mid.x() + coord_t(ix * step), mid.y() + coord_t(iy * step));
                for (const ExPolygon& e : area) if (e.contains(p)) { spots.push_back(p); break; }
            }
        // a strip thinner than the grid still has its corners
        for (const ExPolygon& e : area) for (const Point& p : e.contour.points) if (spots.size() < 6000) spots.push_back(p);

        std::vector<Vec2d> found;
        int tries = 0;
        std::vector<double> clear(spots.size(), std::numeric_limits<double>::max());   // to the nearest one chosen
        for (size_t i = 0; i < spots.size(); ++i) {
            const double d = unscaled((spots[i] - mid).cast<double>().norm());
            // the first of several stands far out, a single one as close to the middle as it can
            clear[i] = count == 1 ? 1e6 - d : 1e6 + d;
        }
        while (found.size() < count && tries++ < 150) {
            const auto best = std::max_element(clear.begin(), clear.end());
            if (best == clear.end() || *best < j.apart()) break;
            const Vec2d p = unscaled(spots[best - clear.begin()]);
            if (!joint_fits(m, j, p)) { *best = -1; continue; }
            found.push_back(p);
            for (size_t i = 0; i < spots.size(); ++i) if (clear[i] >= 0) clear[i] = std::min(clear[i], (unscaled(spots[i]) - p).norm());
        }
        return found;
    };
    std::vector<Vec2d> found = choose(area);
    // well inside the face there isn't room for all of them: use it up to the edge
    if (found.size() < count) { std::vector<Vec2d> more = choose(room); if (more.size() > found.size()) found = std::move(more); }
    return found;
}

// Gives the piece below the plane its pegs (up) or holes (down): the cut face is taken off and made again with
// their outlines in it. False when the face can't be made again.
static bool add_joints(indexed_triangle_set& its, float z, const Joints& j, const std::vector<Vec2d>& at, bool peg)
{
    if (at.empty()) return true;
    its_merge_vertices(its);
    auto on = [&](int v) { return std::abs(its.vertices[v].z() - z) < 1e-4f; };
    std::vector<Vec3i32> rest;
    std::map<std::pair<int, int>, int> edges;   // each edge of the face, less the ones two of its triangles share
    double before = 0;
    std::map<std::pair<coord_t, coord_t>, int> known;
    std::vector<int> same(its.vertices.size());
    for (size_t i = 0; i < same.size(); ++i) {
        same[i] = int(i);
        if (!on(int(i))) continue;
        const Point p = Point::new_scale(its.vertices[i].x(), its.vertices[i].y());
        same[i] = known.emplace(std::make_pair(p.x(), p.y()), int(i)).first->second;
    }
    for (Vec3i32 t : its.indices) {
        for (int k = 0; k < 3; ++k) t[k] = same[t[k]];
        if (t[0] == t[1] || t[1] == t[2] || t[0] == t[2]) continue;
        bool face = on(t[0]) && on(t[1]) && on(t[2]);
        if (face) {
            const Vec2d a = its.vertices[t[0]].head<2>().cast<double>(), b = its.vertices[t[1]].head<2>().cast<double>(), c = its.vertices[t[2]].head<2>().cast<double>();
            const double s = ((b - a).x() * (c - a).y() - (b - a).y() * (c - a).x()) / 2;
            face = s > 0;
            if (face) before += s;
        }
        if (!face) { rest.push_back(t); continue; }
        for (int k = 0; k < 3; ++k) {
            const int a = t[k], b = t[(k + 1) % 3];
            auto back = edges.find({b, a});
            if (back != edges.end()) { if (--back->second == 0) edges.erase(back); }
            else ++edges[{a, b}];
        }
    }
    if (edges.empty()) return false;

    Points points;
    std::vector<int> vertex;          // of the mesh, by point of the face
    std::map<int, uint32_t> index;    // … and the other way round
    auto point_of = [&](int v) {
        auto [it, fresh] = index.emplace(v, uint32_t(points.size()));
        if (fresh) { points.push_back(Point::new_scale(its.vertices[v].x(), its.vertices[v].y())); vertex.push_back(v); }
        return it->second;
    };
    Triangulation::HalfEdges outline;
    for (auto& [e, n] : edges) outline.emplace_back(point_of(e.first), point_of(e.second));

    double taken = 0;
    for (const Vec2d& c : at) for (const Stem& stem : joint_stems(j, c, peg)) {
        const std::vector<Vec2d>& mouth = stem.rings.front();
        const int n = int(mouth.size()), levels = int(stem.rings.size()), base = int(its.vertices.size());
        Vec2d mid = Vec2d::Zero();
        for (int l = 0; l < levels; ++l)
            for (const Vec2d& p : stem.rings[l]) {
                its.vertices.emplace_back(float(p.x()), float(p.y()), l == 0 ? z : float(z + (peg ? stem.h[l] : -stem.h[l])));
                if (l == levels - 1) mid += p / n;
            }
        its.vertices.emplace_back(float(mid.x()), float(mid.y()), float(z + (peg ? stem.h.back() : -stem.h.back())));
        for (int i = 0; i < n; ++i) {
            const int k = (i + 1) % n;
            outline.emplace_back(point_of(base + k), point_of(base + i));   // the face lies outside of it
            for (int l = 0; l + 1 < levels; ++l) {
                const int a = base + l * n + i, b = base + l * n + k;
                rest.emplace_back(a, b, b + n);
                rest.emplace_back(a, b + n, a + n);
            }
            rest.emplace_back(base + levels * n, base + (levels - 1) * n + i, base + (levels - 1) * n + k);
            taken += (mouth[i] - c).x() * (mouth[k] - c).y() / 2 - (mouth[i] - c).y() * (mouth[k] - c).x() / 2;
        }
    }
    std::sort(outline.begin(), outline.end());
    double after = 0;
    for (const Vec3i32& t : Triangulation::triangulate(points, outline)) {
        for (int k = 0; k < 3; ++k) if (t[k] < 0 || size_t(t[k]) >= vertex.size()) return false;
        const Vec2d a = unscaled(points[t[0]]), b = unscaled(points[t[1]]), c = unscaled(points[t[2]]);
        after += ((b - a).x() * (c - a).y() - (b - a).y() * (c - a).x()) / 2;
        rest.emplace_back(vertex[t[0]], vertex[t[1]], vertex[t[2]]);
    }
    if (std::abs(before - taken - after) > 1e-3 * before + 1e-3) {
        LOGE("add_joints: the face was %.4f mm2, less %.4f, and came out as %.4f", before, taken, after);
        return false;
    }
    its.indices = std::move(rest);
    return true;
}

static void flip_over(indexed_triangle_set& its, float z)
{
    for (Vec3f& v : its.vertices) v.z() = 2 * z - v.z();
    for (Vec3i32& t : its.indices) std::swap(t[1], t[2]);
}

// A dowel on its own, standing on the plate.
static indexed_triangle_set make_dowel(const Joints& j)
{
    indexed_triangle_set its;
    const std::vector<Vec2d> ring = joint_ring(j, Vec2d::Zero(), j.peg());
    const int n = int(ring.size());
    for (float h : {0.f, float(2 * j.depth)}) for (const Vec2d& p : ring) its.vertices.emplace_back(float(p.x()), float(p.y()), h);
    its.vertices.emplace_back(0.f, 0.f, 0.f);
    its.vertices.emplace_back(0.f, 0.f, float(2 * j.depth));
    for (int i = 0; i < n; ++i) {
        const int k = (i + 1) % n;
        its.indices.emplace_back(i, k, k + n);
        its.indices.emplace_back(i, k + n, i + n);
        its.indices.emplace_back(2 * n + 1, i + n, k + n);
        its.indices.emplace_back(2 * n, k, i);
    }
    return its;
}

// A turn that brings the direction a cut looks in onto Z, where the engine cuts: `frame`, whose rows are the two
// directions of the cut face and the one square to it (a cut at an angle), or else the one of `axis`.
static Matrix3d cut_turn(const json& req)
{
    Matrix3d turn = Matrix3d::Identity();
    if (req.contains("frame") && req["frame"].size() == 9) {
        Matrix3d f;
        for (int i = 0; i < 9; ++i) f(i / 3, i % 3) = req["frame"][i].get<double>();
        // made exactly square again: the way back is its transpose
        const Vec3d n = f.row(2).transpose().normalized();
        const Vec3d v = n.cross(Vec3d(f.row(0).transpose())).normalized();
        const Vec3d u = v.cross(n);
        if (!n.allFinite() || !v.allFinite() || v.norm() < 0.5) throw Slic3r::RuntimeError("Not a direction to cut in");
        turn << u.x(), u.y(), u.z(), v.x(), v.y(), v.z(), n.x(), n.y(), n.z();
        return turn;
    }
    const int axis = std::clamp(req.value("axis", 2), 0, 2);
    if (axis == 0) turn << 0, 1, 0,  0, 0, 1,  1, 0, 0;
    if (axis == 1) turn << 0, 0, 1,  1, 0, 0,  0, 1, 0;
    return turn;
}

static CutParts cut_parts(const ModelObject* mo, const Matrix3d& m, float z)
{
    CutParts parts;
    parts.z = z;
    for (const ModelVolume* v : mo->volumes) {
        if (!v->is_model_part()) continue;
        TriangleMesh mesh = v->mesh();
        mesh.transform(v->get_matrix());
        mesh.transform(m, m.determinant() < 0);
        parts.its.push_back(std::move(mesh.its));
    }
    return parts;
}

// ---------------------------------------------------------------- dovetail
//
// A tongue along the whole cut face of the piece below, wider at its top than at the face, and a slot for it in the other
// one: they slide together from the side. There can be several side by side, and they can narrow along their way: then the
// pieces wedge tight at the end of it. Each piece is the part with one long solid taken off, by CGAL's exact booleans.

struct Dovetail {
    static constexpr double FLAPS = PI / 3;   // the desktop's own first value
    double width = 10, depth = 5, gap = 0.15, shift = 0;   // width at the face; shift of its middle from that of the face
    bool across = false;                                   // runs along u instead of v
    int count = 1;                                         // side by side, `pitch` from middle to middle
    double pitch = 0;
    double narrow = 0;                                     // how much either side comes in for each mm of the way; < 0: goes out
    Vec2d mid = Vec2d::Zero();                             // of the cut face

    // half as wide, h from the face and at t (u or v) of the way; the width asked for is the one half way
    double tongue(double h, double t) const { return width / 2 + h / std::tan(FLAPS) - narrow * (t - (across ? mid.x() : mid.y())); }
    // the wall leans two ways, and the gap is square to it
    double room() const { const double flap = 1 / std::tan(FLAPS); return gap * std::sqrt(1 + flap * flap + narrow * narrow); }
    double slot(double h, double t) const { return tongue(h, t) + room(); }
    double tongue(double h) const { return tongue(h, across ? mid.x() : mid.y()); }
    double slot(double h) const { return tongue(h) + room(); }
    double slot_depth() const { return depth + gap; }
    Vec2d centre(int k) const { const double off = shift + (k - (count - 1) / 2.) * pitch; return mid + (across ? Vec2d(0, off) : Vec2d(off, 0)); }
};

static bool is_dovetail(const json& req)
{
    return req.contains("joints") && req["joints"].is_object() && req["joints"].value("type", std::string()) == "dovetail";
}

// `m` with its outlines: the dovetail is placed from the middle of the cut face
static Dovetail read_dovetail(const json& j, const CutParts& m)
{
    Dovetail d;
    d.width = std::clamp(j.value("size", 10.), 1., 500.);
    d.depth = std::clamp(j.value("depth", 5.), 0.5, 200.);
    d.gap = std::clamp(j.value("gap", 0.15), 0., 2.);
    d.shift = std::clamp(j.value("shift", 0.), -1000., 1000.);
    d.across = j.value("across", false);
    BoundingBox bb;
    for (auto* side : {&m.below, &m.above}) for (const ExPolygons& e : *side) if (!e.empty()) bb.merge(get_extents(e));
    if (bb.defined) d.mid = unscaled(bb.center());
    d.count = std::clamp(j.value("count", 1), 1, 12);
    const Vec2d face = bb.defined ? Vec2d(unscaled(bb.size())) : Vec2d(0, 0);
    d.pitch = (d.across ? face.y() : face.x()) / d.count;
    d.narrow = std::tan(Geometry::deg2rad(std::clamp(j.value("narrow", 0.), -30., 30.)));
    return d;
}

// Whether each tongue and the walls of its slot have material to be made of, along most of the way.
static std::vector<bool> dovetail_fits(const CutParts& m, const Dovetail& d)
{
    const double top = d.slot_depth();
    const std::vector<double> hs{0.01, top / 2, top - 0.01, top + JOINT_WALL};
    std::vector<ExPolygons> at(hs.size());
    ExPolygons under;
    BoundingBox bb;
    for (size_t p = 0; p < m.its.size(); ++p) {
        std::vector<float> zs;
        for (double h : hs) zs.push_back(float(m.z + h));
        std::vector<ExPolygons> s = slice_mesh_ex(m.its[p], zs);
        for (size_t i = 0; i < hs.size(); ++i) append(at[i], s[i]);
        append(under, m.below[p]);
    }
    for (ExPolygons& e : at) { e = union_ex(e); if (!e.empty()) bb.merge(get_extents(e)); }
    under = union_ex(under);
    if (!under.empty()) bb.merge(get_extents(under));
    std::vector<bool> fits(d.count, false);
    if (!bb.defined) return fits;
    const Vec2d lo = unscaled(bb.min) - Vec2d(1, 1), hi = unscaled(bb.max) + Vec2d(1, 1);
    const double from = d.across ? lo.x() : lo.y(), to = d.across ? hi.x() : hi.y();
    // the narrow end is still something, and there is a wall between two slots at the wide one
    if (std::min(d.tongue(0, from), d.tongue(0, to)) < 0.5) return fits;
    if (d.count > 1 && d.pitch < 2 * std::max(d.slot(top, from), d.slot(top, to)) + JOINT_WALL) return fits;
    using Edge = std::function<double(double)>;   // how far beside the middle, by the place along the way
    // how much of the way there is material between two such edges, in mm
    auto length = [&](const ExPolygons& area, const Vec2d& c, const Edge& w1, const Edge& w2) {
        auto at = [&](double t, const Edge& w) { return d.across ? Point::new_scale(t, c.y() + w(t)) : Point::new_scale(c.x() + w(t), t); };
        Polygon outline({at(from, w1), at(from, w2), at(to, w2), at(to, w1)});
        outline.make_counter_clockwise();
        const ExPolygon band(outline);
        double sum = 0;
        for (const ExPolygon& e : intersection_ex(area, ExPolygons{band})) sum += e.area();
        const double half_way = (from + to) / 2;
        return sum * SCALING_FACTOR * SCALING_FACTOR / (w2(half_way) - w1(half_way));
    };
    // the side of a tongue or slot at height h, `more` mm further out
    auto side = [&](bool slot, double h, int sign, double more) -> Edge {
        return [&d, slot, h, sign, more](double t) { return sign * ((slot ? d.slot(h, t) : d.tongue(h, t)) + more); }; };
    for (int k = 0; k < d.count; ++k) {
        const Vec2d c = d.centre(k);
        const double run = length(at[0], c, side(true, 0, -1, 0), side(true, 0, 1, 0)), most = 0.6 * run;
        bool ok = run >= 2 && length(under, c, side(false, 0, -1, 0), side(false, 0, 1, 0)) >= most;
        for (size_t i = 0; i < 3 && ok; ++i)
            ok = length(at[i], c, side(true, hs[i], -1, 1.2), side(true, hs[i], -1, 0)) >= most && length(at[i], c, side(true, hs[i], 1, 0), side(true, hs[i], 1, 1.2)) >= most;
        fits[k] = ok && length(at[3], c, side(true, top, -1, 0), side(true, top, 1, 0)) >= most;
    }
    return fits;
}

// What the piece below (or above) has to lose: everything past the cut face but the tongues, or everything before it and the slots.
static indexed_triangle_set dovetail_cutter(const Dovetail& d, const BoundingBoxf3& bb, float z, bool below)
{
    const double l = bb.size().norm() + std::abs(d.shift) + d.count * (d.pitch + d.slot(d.slot_depth())) + 10;
    const double h = below ? d.depth : d.slot_depth();
    // Seen from the end: a row of points at the face and one where the tongues stop, from left to right, the corner of the
    // big block at either end of both, and the block's far corners. The two ends of the cutter have the same points, moved.
    const int teeth = d.count, row = 2 * teeth + 2, n = 2 * row + 2;
    const double ends[2] = {(d.across ? bb.min.x() : bb.min.y()) - 1, (d.across ? bb.max.x() : bb.max.y()) + 1};
    indexed_triangle_set its;
    for (double t : ends) {
        auto put = [&](double u, double up) {
            const Vec2d c = d.centre(0);
            its.vertices.push_back((d.across ? Vec3d(t, c.y() + u, z + up) : Vec3d(c.x() + u, t, z + up)).cast<float>());
        };
        for (double up : {0., h}) {
            put(-l, up);
            for (int k = 0; k < teeth; ++k) {
                const double w = below ? d.tongue(up, t) : d.slot(up, t);
                put(k * d.pitch - w, up);
                put(k * d.pitch + w, up);
            }
            put(l, up);
        }
        put(-l, below ? l : -l);
        put(l, below ? l : -l);
    }
    std::vector<Vec3i32> cap;
    auto quad = [&](int k) { cap.emplace_back(k, k + 1, row + k + 1); cap.emplace_back(k, row + k + 1, row + k); };   // between the rows
    if (below) {
        for (int k = 0; k + 1 < row; k += 2) quad(k);              // beside and between the tongues
        for (int k = 0; k + 1 < row; ++k) cap.emplace_back(row + k, row + k + 1, 2 * row);
        cap.emplace_back(2 * row - 1, 2 * row + 1, 2 * row);
    } else {
        for (int k = 1; k + 1 < row; k += 2) quad(k);              // the slots
        for (int k = 0; k + 1 < row; ++k) cap.emplace_back(2 * row, k + 1, k);
        cap.emplace_back(2 * row, 2 * row + 1, row - 1);
    }
    // the walls stand on the edges only one triangle of the cap has
    std::set<std::pair<int, int>> edges;
    for (const Vec3i32& c : cap) {
        its.indices.emplace_back(c[0], c[2], c[1]);
        its.indices.emplace_back(c[0] + n, c[1] + n, c[2] + n);
        for (int k = 0; k < 3; ++k) edges.emplace(c[k], c[(k + 1) % 3]);
    }
    for (const auto& [a, b] : edges) {
        if (edges.count({b, a})) continue;
        its.indices.emplace_back(a, b, b + n);
        its.indices.emplace_back(a, b + n, a + n);
    }
    its_compactify_vertices(its);
    if (its_volume(its) < 0) its_flip_triangles(its);
    return its;
}

// One part cut with a dovetail. False when its surface is not one the booleans can work with.
static bool dovetail_cut(const indexed_triangle_set& part, const Dovetail& d, float z, indexed_triangle_set& lower, indexed_triangle_set& upper)
{
    indexed_triangle_set whole = part;
    its_merge_vertices(whole);
    its_remove_degenerate_faces(whole);
    if (its_num_open_edges(whole) > 0) { LOGE("dovetail: the surface is open"); return false; }
    const BoundingBoxf3 bb = TriangleMesh(whole).bounding_box();
    const double volume = its_volume(whole);
    lower = whole; upper = whole;
    try {
        // a part that is all on one side has nothing to lose there, and all of it on the other
        MeshBoolean::cgal::minus(lower, dovetail_cutter(d, bb, z, true));
        MeshBoolean::cgal::minus(upper, dovetail_cutter(d, bb, z, false));
    } catch (const std::exception& e) {
        LOGE("dovetail: %s", e.what());
        return false;
    }
    const double left = (lower.indices.empty() ? 0. : its_volume(lower)) + (upper.indices.empty() ? 0. : its_volume(upper));
    // what is lost is the gap, no more
    const double h = d.slot_depth();
    const double room = d.count * ((d.slot(0) + d.slot(h)) * h - (d.tongue(0) + d.tongue(d.depth)) * d.depth) * bb.size().norm();
    if (left > volume * 1.001 + 0.01 || left < volume * 0.999 - room - 0.01) {
        LOGE("dovetail: %.3f mm3 came out as %.3f", volume, left);
        return false;
    }
    return true;
}

// Where connectors can go on a cut, before it is made. Request: that of cutMesh without `out`, with
// joints:{type:"plug"|"dowel"|"snap", shape:"round"|"square"|"hexagon", taper, size, depth, gap, count | points:[[u,v]…]}.
// u, v are the two axes after the cut axis (cut across Z: x, y; across X: y, z; across Y: z, x), or the first two rows of
// `frame`, from the model centre.
// Answer: {points:[[u,v]…], fits:[bool…], face:[[u,v,u,v…]…]}: the places suggested for `count` of them, or whether
// each of `points` will do, and the outline of the cut face. Dovetails are {type:"dovetail", size (their width at the face, half
// way along), depth, gap, shift, across, count, narrow (degrees either side comes in along the way)}: a point for the middle of each.
FN(cutJoints)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        json req = json::parse(jstr(env, jreq));
        const Matrix3d m = cut_turn(req) * read_xf(req);
        // the same model is asked about again with every move of a slider
        static CutParts last;
        static std::string last_key;
        json key = {{"m", req.contains("paths") ? req["paths"] : req["path"]}, {"o", req.value("object", -1)}, {"xf", req.at("xf")},
                    {"axis", req.value("axis", 2)}, {"frame", req.value("frame", json())}};
        if (key.dump() != last_key) {
            Model model;
            FileCache files;
            last = cut_parts(load_merged(model, sources_of(req), req.value("object", -1), files), m, 0);
            last_key = key.dump();
        }
        last.z = (float)req.at("pos").get<double>();
        last.below.clear(); last.above.clear();
        last.outline();
        Joints j = read_joints(req.at("joints"));
        const bool dovetail = is_dovetail(req);
        const Dovetail tail = dovetail ? read_dovetail(req["joints"], last) : Dovetail();
        if (dovetail) j.at.clear();
        else if (req["joints"].contains("count")) j.at = suggest_joints(last, j, std::min<size_t>(req["joints"]["count"].get<size_t>(), 32));
        json points = json::array(), fits = json::array(), face = json::array();
        for (size_t i = 0; i < j.at.size(); ++i) {
            bool ok = joint_fits(last, j, j.at[i]);
            for (size_t k = 0; k < i && ok; ++k) ok = (j.at[k] - j.at[i]).norm() > j.apart() - 1e-3;
            points.push_back({j.at[i].x(), j.at[i].y()});
            fits.push_back(ok);
        }
        if (dovetail) {
            for (int k = 0; k < tail.count; ++k) points.push_back({tail.centre(k).x(), tail.centre(k).y()});
            fits = dovetail_fits(last, tail);
        }
        ExPolygons all;
        for (const auto& e : last.above) append(all, e);
        for (const ExPolygon& e : expolygons_simplify(union_ex(all), scale_(0.03)))
            for (const Polygon& p : to_polygons(e)) {
                json ring = json::array();
                for (const Point& q : p.points) { ring.push_back(unscaled(q.x())); ring.push_back(unscaled(q.y())); }
                face.push_back(ring);
            }
        return out(env, json{{"ok", true}, {"points", points}, {"fits", fits}, {"face", face}});
    } catch (const std::exception& e) {
        LOGE("cutJoints: %s", e.what());
        return out(env, err(e.what()));
    }
}

// ---------------------------------------------------------------- paint on the pieces of a model
// What is painted is kept by triangle, and the pieces have triangles of their own. Those the cut didn't touch take the paint of
// the one they were exactly as it is; on the others Orca's own remap (what the desktop does after a cut) paints what lay there.
// Cut faces and connectors stay unpainted, being new.

// The code of a triangle that is all one state, and whether a code is one of those (its last letter is where it begins).
static std::string one_state(int state)
{
    static const char* digit = "0123456789ABCDEF";
    if (state < 3) return std::string(1, digit[state << 2]);
    if (state < 18) return std::string(1, digit[state - 3]) + "C";
    return std::string(1, digit[std::min(state - 18, 15)]) + "FC";
}
static bool in_one_state(const std::string& code) { return code.empty() || code.back() == '0' || code.back() == '4' || code.back() == '8' || code.back() == 'C'; }

// `source`: the parts of the painted model, in the frame the pieces were made in, triangle by triangle those of `painted`.
// `place` is what took each part there from its own frame.
// `files`: the pieces' files, piece k out of part from[k], its box in the frame of its file box[k]; `back` takes the frame of `source` to
// that of the files. Writes one paint file for all of them together to `path`; false when none of them has any paint.
static bool paint_pieces(const std::vector<indexed_triangle_set>& source, const std::vector<const ModelVolume*>& painted, const std::vector<Transform3d>& place, const std::vector<std::string>& files,
                         const std::vector<int>& from, const std::vector<BoundingBoxf3>& box, const Matrix3d& back, const std::string& path)
{
    bool any = false;
    for (const ModelVolume* v : painted) for (int kind = 0; kind < pkCount; ++kind) any |= !annotation(*v, kind).empty();
    if (!any || files.empty()) return false;
    Model model;
    FileCache cache;
    ModelObject* mo = load_merged(model, files, -1, cache);
    std::vector<ModelVolume*> pieces;
    for (ModelVolume* v : mo->volumes) if (v->is_model_part()) pieces.push_back(v);
    if (pieces.size() != files.size() || from.size() != files.size() || box.size() != files.size()) return false;
    any = false;
    for (size_t k = 0; k < pieces.size(); ++k) {
        ModelVolume& piece = *pieces[k];
        const indexed_triangle_set& whole = source.at(from[k]);
        const ModelVolume& paint = *painted.at(from[k]);
        // mirrored, the corners of a triangle go round the other way, and the way it is divided can't be told that way round
        const bool mirrored = place.at(from[k]).linear().determinant() < 0;
        std::vector<int> kinds;
        for (int kind = 0; kind < pkCount; ++kind) if (!annotation(paint, kind).empty()) kinds.push_back(kind);
        if (kinds.empty()) continue;
        // the piece where it was in the whole: reading a file may have moved it
        indexed_triangle_set its = piece.mesh().its;
        its_transform(its, piece.get_matrix());
        const Vec3d moved = box[k].center() - TriangleMesh(its).bounding_box().center();
        its_transform(its, Transform3d(Eigen::Translation3d(moved)));
        Transform3d turn = Transform3d::Identity();
        turn.linear() = back.transpose();
        its_transform(its, turn);

        const BoundingBoxf3 bb = TriangleMesh(whole).bounding_box();
        const float eps = std::max(2e-4f, float(bb.size().norm()) * 2e-6f);
        const auto tree = AABBTreeIndirect::build_aabb_tree_over_indexed_triangle_set(whole.vertices, whole.indices);
        std::vector<int> same(its.indices.size(), -1);   // the triangle of the whole this one is, corner by corner
        std::vector<char> kept(whole.indices.size(), 0);
        for (size_t f = 0; f < its.indices.size(); ++f) {
            const Vec3f a = its.vertices[its.indices[f][0]], b = its.vertices[its.indices[f][1]], c = its.vertices[its.indices[f][2]];
            Eigen::AlignedBox3f at;
            at.extend(a);
            at.min() -= Vec3f::Constant(eps); at.max() += Vec3f::Constant(eps);
            AABBTreeIndirect::traverse(tree, AABBTreeIndirect::intersecting(at), [&](const auto& node) {
                const size_t i = node.idx;
                if (i >= whole.indices.size()) return true;
                const Vec3i32& t = whole.indices[i];
                if ((whole.vertices[t[0]] - a).cwiseAbs().maxCoeff() > eps || (whole.vertices[t[1]] - b).cwiseAbs().maxCoeff() > eps
                    || (whole.vertices[t[2]] - c).cwiseAbs().maxCoeff() > eps) return true;
                for (int kind : kinds)
                    if (mirrored && !in_one_state(annotation(paint, kind).get_triangle_as_string(int(i)))) return false;
                same[f] = int(i);
                kept[i] = 1;
                return false;
            });
        }
        // what is left of the piece, and what is left to look for on it
        indexed_triangle_set rest;
        std::vector<int> rest_of;
        rest.vertices = its.vertices;
        for (size_t f = 0; f < same.size(); ++f) if (same[f] < 0) { rest.indices.push_back(its.indices[f]); rest_of.push_back(int(f)); }
        its_compactify_vertices(rest);
        for (int kind : kinds) {
            const FacetsAnnotation& was = annotation(paint, kind);
            FacetsAnnotation& now = annotation(piece, kind);
            std::vector<std::string> code(its.indices.size());
            for (size_t f = 0; f < same.size(); ++f) if (same[f] >= 0) code[f] = was.get_triangle_as_string(same[f]);
            if (!rest.indices.empty()) {
                indexed_triangle_set torn;
                std::vector<std::string> torn_code;
                if (mirrored) {
                    // every painted bit of the surface as a triangle of its own, all of it one colour
                    const std::vector<bool>& used = was.get_data().used_states;
                    for (size_t state = 1; state < used.size(); ++state) {
                        if (!used[state]) continue;
                        indexed_triangle_set bits = was.get_facets(paint, EnforcerBlockerType(state));
                        its_transform(bits, place[from[k]]);
                        its_flip_triangles(bits);
                        torn_code.insert(torn_code.end(), bits.indices.size(), one_state(int(state)));
                        its_merge(torn, bits);
                    }
                } else {
                    torn.vertices = whole.vertices;
                    for (const auto& entry : was.get_data().triangles_to_split)
                        if (!kept[entry.triangle_idx]) { torn.indices.push_back(whole.indices[entry.triangle_idx]); torn_code.push_back(was.get_triangle_as_string(entry.triangle_idx)); }
                }
                if (!torn.indices.empty()) {
                    its_compactify_vertices(torn);
                    now.set_data(TriangleSelector::TriangleSplittingData());
                    for (size_t i = 0; i < torn_code.size(); ++i) now.set_triangle_from_string(int(i), torn_code[i]);
                    const TriangleSelector::TriangleSplittingData data = now.get_data();
                    now.set_data(TriangleSelector::remap_painting(torn, data, rest, Transform3d::Identity(), std::nullopt));
                    for (const auto& entry : now.get_data().triangles_to_split) code[rest_of[entry.triangle_idx]] = now.get_triangle_as_string(entry.triangle_idx);
                }
            }
            now.set_data(TriangleSelector::TriangleSplittingData());
            for (size_t f = 0; f < code.size(); ++f) if (!code[f].empty()) { now.set_triangle_from_string(int(f), code[f]); any = true; }
            now.shrink_to_fit();
        }
    }
    if (any && !write_paint(*mo, path)) { boost::system::error_code ec; fs::remove(path, ec); return false; }
    return any;
}

// The same, for a job that is worth finishing without the paint when that can't be carried over.
static bool try_paint_pieces(const std::vector<indexed_triangle_set>& source, const std::vector<const ModelVolume*>& painted, const std::vector<Transform3d>& place, const std::vector<std::string>& files,
                             const std::vector<int>& from, const std::vector<BoundingBoxf3>& box, const Matrix3d& back, const std::string& path)
{
    try {
        return paint_pieces(source, painted, place, files, from, box, back, path);
    } catch (const std::exception& e) {
        LOGE("paint on the pieces: %s", e.what());
        boost::system::error_code ec;
        fs::remove(path, ec);
        return false;
    }
}

// Cut an object with a plane square to one axis, or in any other direction with `frame` (see cut_turn). `pos` is measured
// along that axis or direction in the object's own placed frame (xf applied, origin at the model centre). Every part of the model is cut on its
// own, so the two sides keep their parts (and with them their filaments); each piece is written as
// an STL with the transform baked in, all in one frame. What is painted goes into a paint file for each side.
// Raised text the cut goes through is cut with the model, by the plane alone: each of `texts` is {file, m[9], at[3]} as in a made
// shape, with `frame`, the m of the text lying flat when `m` is that of text that follows the surface.
// Request: {path | paths[], object?, xf[9], axis 0..2 | frame[9], pos, out:"<path prefix>", joints?: as for cutJoints, with points, texts?}
// Answer: {parts:[{side:"a"|"b", paths[], from[] (which part of the model each file came from), paint?, cx…sz}], dowel?, dowels?}:
// the file of one dowel and how many of them the holes take; and texts:[{a?, b?}], for each text what of it is on either side:
// {path (one unit across, as artMesh writes it), m[9], at[3], sx, sy: its size}, in the frame the pieces are in.
FN(cutMesh)(JNIEnv* env, jobject, jstring jreq)
{
    std::vector<std::string> written;
    try {
        json req = json::parse(jstr(env, jreq));
        Model model;
        FileCache files;
        ModelObject* mo = load_merged(model, sources_of(req), req.value("object", -1), files);
        const Matrix3d xf = read_xf(req);
        const Matrix3d turn = cut_turn(req);
        const Matrix3d back = turn.transpose();
        const float z = (float)req.at("pos").get<double>();
        const std::string prefix = req.at("out").get<std::string>();

        struct Side { std::vector<std::string> paths; std::vector<int> from; std::vector<BoundingBoxf3> box; BoundingBoxf3 bb; size_t triangles = 0; };
        Side sides[2];
        auto emit = [&](indexed_triangle_set& its, int side, int part) {
            its_remove_degenerate_faces(its);
            its_compactify_vertices(its);
            if (its.indices.empty()) return;
            TriangleMesh piece(std::move(its));
            piece.transform(back, false);
            const BoundingBoxf3 bb = piece.bounding_box();
            if (bb.size().minCoeff() < 1e-3) return;
            const std::string name = std::string(side == 0 ? "a" : "b") + std::to_string(part);
            const std::string path = prefix + "_" + name + ".stl";
            if (!its_write_stl_binary(path.c_str(), name.c_str(), piece.its)) throw Slic3r::RuntimeError("Couldn't write " + path);
            written.push_back(path);
            sides[side].paths.push_back(path);
            sides[side].from.push_back(part);
            sides[side].box.push_back(bb);
            sides[side].bb.merge(bb);
            sides[side].triangles += piece.its.indices.size();
        };
        CutParts whole = cut_parts(mo, turn * xf, z);
        // the connectors each part gets on either side of the cut
        Joints joints;
        std::vector<std::vector<Vec2d>> low(whole.its.size()), high(whole.its.size());
        const bool dovetail = is_dovetail(req);
        Dovetail tail;
        if (dovetail) {
            whole.outline();
            tail = read_dovetail(req["joints"], whole);
            const std::vector<bool> fits = dovetail_fits(whole, tail);
            if (std::find(fits.begin(), fits.end(), false) != fits.end()) return out(env, err("The dovetail doesn't fit where it was put"));
        } else if (req.contains("joints") && req["joints"].is_object()) {
            joints = read_joints(req["joints"]);
            whole.outline();
            for (size_t i = 0; i < joints.at.size(); ++i) {
                JointPlace at;
                bool ok = joint_fits(whole, joints, joints.at[i], &at);
                for (size_t k = 0; k < i && ok; ++k) ok = (joints.at[k] - joints.at[i]).norm() > joints.apart() - 1e-3;
                if (!ok) return out(env, err("A connector doesn't fit where it was put"));
                low[at.below].push_back(joints.at[i]);
                high[at.above].push_back(joints.at[i]);
            }
        }
        for (size_t part = 0; part < whole.its.size(); ++part) {
            indexed_triangle_set upper, lower;
            if (dovetail) {
                if (!dovetail_cut(whole.its[part], tail, z, lower, upper))
                    throw Slic3r::RuntimeError("This model's surface is too damaged for a dovetail. A cut without one, or with pegs, may still work.");
                emit(lower, 0, int(part));
                emit(upper, 1, int(part));
                continue;
            }
            cut_mesh(whole.its[part], z, &upper, &lower, true);
            bool ok = add_joints(lower, z, joints, low[part], !joints.dowel);
            if (ok && !high[part].empty()) {
                flip_over(upper, z);
                ok = add_joints(upper, z, joints, high[part], false);
                flip_over(upper, z);
            }
            if (!ok) throw Slic3r::RuntimeError("This cut face is too damaged for connectors. The cut works without them.");
            emit(lower, 0, int(part));
            emit(upper, 1, int(part));
        }
        if (sides[0].paths.empty() || sides[1].paths.empty()) {
            for (auto& path : written) fs::remove(path);
            return out(env, err("The cut doesn't go through the model"));
        }
        std::vector<const ModelVolume*> painted;
        std::vector<Transform3d> place;
        for (const ModelVolume* v : mo->volumes) {
            if (!v->is_model_part()) continue;
            painted.push_back(v);
            place.push_back(Transform3d(turn * xf) * v->get_matrix());
        }
        json parts = json::array();
        for (int i = 0; i < 2; ++i) {
            const Vec3d c = sides[i].bb.center(), sz = sides[i].bb.size();
            parts.push_back({{"side", i == 0 ? "a" : "b"}, {"paths", sides[i].paths}, {"from", sides[i].from},
                             {"cx", c.x()}, {"cy", c.y()}, {"cz", c.z()}, {"sx", sz.x()}, {"sy", sz.y()}, {"sz", sz.z()},
                             {"triangles", sides[i].triangles}});
            const std::string paint = prefix + (i == 0 ? "_a" : "_b") + ".orcapaint";
            if (try_paint_pieces(whole.its, painted, place, sides[i].paths, sides[i].from, sides[i].box, back, paint)) {
                written.push_back(paint);
                parts.back()["paint"] = paint;
            }
        }
        json answer = {{"ok", true}, {"parts", parts}};
        if (req.contains("texts") && req["texts"].is_array()) {
            json texts = json::array();
            for (size_t k = 0; k < req["texts"].size(); ++k) {
                const json& tx = req["texts"][k];
                Matrix3d m, flat;
                Vec3d at;
                const json& lying = tx.contains("frame") ? tx["frame"] : tx.at("m");
                for (int i = 0; i < 9; ++i) { m(i / 3, i % 3) = tx.at("m").at(i).get<double>(); flat(i / 3, i % 3) = lying.at(i).get<double>(); }
                for (int i = 0; i < 3; ++i) at(i) = tx.at("at").at(i).get<double>();
                TriangleMesh art;
                if (!art.ReadSTLFile(tx.at("file").get<std::string>().c_str()) || art.empty()) throw Slic3r::RuntimeError("Couldn't read the text");
                Transform3d place = Transform3d::Identity();
                place.linear() = turn * xf * m;
                place.translation() = turn * xf * at;
                art.transform(place, place.linear().determinant() < 0.);
                indexed_triangle_set half[2];
                cut_mesh(art.its, z, &half[1], &half[0], true);
                // along the text, up it and out of its face, as printed
                Matrix3d axes = xf * flat;
                for (int c = 0; c < 3; ++c) axes.col(c).normalize();
                Transform3d view = Transform3d::Identity();
                view.linear() = axes.inverse() * back;
                json both = json::object();
                for (int i = 0; i < 2; ++i) {
                    its_remove_degenerate_faces(half[i]);
                    its_compactify_vertices(half[i]);
                    if (half[i].indices.empty()) continue;
                    TriangleMesh piece(std::move(half[i]));
                    piece.transform(view, view.linear().determinant() < 0.);
                    const BoundingBoxf3 bb = piece.bounding_box();
                    const Vec3d size = bb.size(), middle = bb.center();
                    if (size.minCoeff() < 0.01) continue;
                    for (Vec3f& p : piece.its.vertices) p = (p.cast<double>() - middle).cwiseQuotient(size).cast<float>();
                    const std::string side = i == 0 ? "a" : "b", path = prefix + "_text" + std::to_string(k) + side + ".stl";
                    if (!its_write_stl_binary(path.c_str(), "text", piece.its)) throw Slic3r::RuntimeError("Couldn't write " + path);
                    written.push_back(path);
                    const Matrix3d to = axes * size.asDiagonal();
                    const Vec3d where = axes * middle;
                    json jm = json::array();
                    for (int n = 0; n < 9; ++n) jm.push_back(to(n / 3, n % 3));
                    both[side] = {{"path", path}, {"m", jm}, {"at", {where.x(), where.y(), where.z()}}, {"sx", size.x()}, {"sy", size.y()}};
                }
                texts.push_back(both);
            }
            answer["texts"] = texts;
        }
        if (joints.dowel && !joints.at.empty()) {
            const std::string path = prefix + "_dowel.stl";
            if (!its_write_stl_binary(path.c_str(), "dowel", make_dowel(joints))) throw Slic3r::RuntimeError("Couldn't write " + path);
            answer["dowel"] = path;
            answer["dowels"] = joints.at.size();
        }
        return out(env, answer);
    } catch (const std::exception& e) {
        LOGE("cutMesh: %s", e.what());
        boost::system::error_code ec;
        for (auto& path : written) fs::remove(path, ec);
        return out(env, err(e.what()));
    }
}

// Takes a model apart, without moving anything: into its parts when it has several and `by` is "parts",
// or into the pieces of its surface that don't touch each other ("shells", the desktop's own its_split).
// The pieces are written as STL files in the frame of the model as load_merged leaves it (no transform
// baked in), so the app keeps the model's turn and size and works out from c where each piece stands.
// What is painted goes into a paint file for each piece, or with `together` one for all of them as parts of a model.
// With `moves` nothing comes apart: the model is written with its parts (by "parts", together) where they were moved to, each
// {part, m[9], from[3], to[3]}: turned and sized by m about `from`, which comes to lie at `to`. The parts in `leave` are left out.
// Request: {path | paths[], object?, by:"parts"|"shells", together?, out:"<path prefix>", most?: pieces allowed, moves?, leave?}
// Answer: {pieces:[{path, from (which part of the model it came out of), c:[x,y,z], triangles, paint?}], paint?}
FN(splitMesh)(JNIEnv* env, jobject, jstring jreq)
{
    std::vector<std::string> written;
    try {
        json req = json::parse(jstr(env, jreq));
        Model model;
        FileCache files;
        ModelObject* mo = load_merged(model, sources_of(req), req.value("object", -1), files);
        const bool shells = req.value("by", std::string("shells")) == "shells";
        const std::string prefix = req.at("out").get<std::string>();
        const size_t most = req.value("most", size_t(200));
        const bool moving = req.contains("moves");
        const std::vector<int> leave = req.value("leave", std::vector<int>());

        struct Piece { indexed_triangle_set its; int from; };
        std::vector<Piece> found;
        std::vector<indexed_triangle_set> whole;
        std::vector<const ModelVolume*> painted;
        std::vector<Transform3d> place;
        int part = 0;
        for (const ModelVolume* v : mo->volumes) {
            if (!v->is_model_part()) continue;
            TriangleMesh mesh = v->mesh();
            const Transform3d t = v->get_matrix();
            mesh.transform(t, t.linear().determinant() < 0);
            std::vector<indexed_triangle_set> its;
            if (std::find(leave.begin(), leave.end(), part) != leave.end()) {}
            else if (shells) its = its_split(mesh.its);
            else its.push_back(mesh.its);
            whole.push_back(mesh.its);
            painted.push_back(v);
            place.push_back(t);
            for (indexed_triangle_set& one : its) {
                its_remove_degenerate_faces(one);
                its_compactify_vertices(one);
                // a stray sliver of a few flat triangles is no piece of its own
                if (one.indices.size() < 4 || bounding_box(one).size().minCoeff() < 1e-3) continue;
                found.push_back({std::move(one), part});
            }
            ++part;
        }
        if (found.empty()) return out(env, err("Nothing would be left of this model"));
        if (found.size() < 2 && !moving) return out(env, json{{"ok", false}, {"kind", "whole"}, {"error", "This model is a single piece"}});
        if (found.size() > most)
            return out(env, json{{"ok", false}, {"kind", "many"}, {"count", found.size()}, {"error", "This model comes apart into " + std::to_string(found.size()) + " pieces, too many to handle one by one"}});

        const bool together = req.value("together", false);
        std::vector<int> from;
        std::vector<BoundingBoxf3> box;
        json pieces = json::array();
        for (size_t i = 0; i < found.size(); ++i) {
            const std::string name = "p" + std::to_string(i + 1), path = prefix + "_" + name + ".stl";
            if (!its_write_stl_binary(path.c_str(), name.c_str(), found[i].its)) throw Slic3r::RuntimeError("Couldn't write " + path);
            written.push_back(path);
            const auto c = bounding_box(found[i].its).center();
            pieces.push_back({{"path", path}, {"from", found[i].from}, {"c", {c.x(), c.y(), c.z()}}, {"triangles", found[i].its.indices.size()}});
            from.push_back(found[i].from);
            box.push_back(TriangleMesh(found[i].its).bounding_box());
        }
        json answer = {{"ok", true}};
        const std::vector<std::string> made = written;
        for (size_t i = 0; i < (together ? 1 : made.size()); ++i) {
            const std::string paint = (together ? prefix : prefix + "_p" + std::to_string(i + 1)) + ".orcapaint";
            if (!(together ? try_paint_pieces(whole, painted, place, made, from, box, Matrix3d::Identity(), paint)
                           : try_paint_pieces(whole, painted, place, {made[i]}, {from[i]}, {box[i]}, Matrix3d::Identity(), paint))) continue;
            written.push_back(paint);
            (together ? answer : pieces[i])["paint"] = paint;
        }
        // the paint goes by the number of a triangle: it stays on a part that is moved after it was looked up
        if (moving) for (const json& move : req["moves"]) for (size_t i = 0; i < found.size(); ++i) {
            if (found[i].from != move.at("part").get<int>()) continue;
            Matrix3d m; Vec3d a, b;
            for (int k = 0; k < 9; ++k) m(k / 3, k % 3) = move.at("m").at(k).get<double>();
            for (int k = 0; k < 3; ++k) { a(k) = move.at("from").at(k).get<double>(); b(k) = move.at("to").at(k).get<double>(); }
            if (!m.allFinite() || !a.allFinite() || !b.allFinite() || m.determinant() < 1e-9) throw Slic3r::RuntimeError("A part can't be moved like that");
            for (Vec3f& v : found[i].its.vertices) v = (m * (v.cast<double>() - a) + b).cast<float>();
            if (!its_write_stl_binary(made[i].c_str(), ("p" + std::to_string(i + 1)).c_str(), found[i].its)) throw Slic3r::RuntimeError("Couldn't write " + made[i]);
            const auto c = bounding_box(found[i].its).center();
            pieces[i]["c"] = {c.x(), c.y(), c.z()};
        }
        answer["pieces"] = pieces;
        return out(env, answer);
    } catch (const std::exception& e) {
        LOGE("splitMesh: %s", e.what());
        boost::system::error_code ec;
        for (auto& path : written) fs::remove(path, ec);
        return out(env, err(e.what()));
    }
}

// A colour of a drawing and what is seen of it: what lies over it is left out, so that the colours fit together side by side.
struct Ink { Rgba colour; ExPolygons seen; double area = 0; };

std::string hex_colour(const Rgba& c)
{
    char text[8];
    snprintf(text, sizeof text, "#%02X%02X%02X", c.r, c.g, c.b);
    return text;
}

// The colours of a drawing, those at the bottom first. Colours that hardly differ are one, and of more than `most` the
// ones most alike are put together. A gradient counts as the colour in its middle.
std::vector<Ink> drawing_inks(const NSVGimage& image, ExPolygonsWithIds&& drawn, double least, size_t most)
{
    std::vector<const NSVGshape*> shapes;
    for (const NSVGshape* s = image.shapes; s; s = s->next) shapes.push_back(s);
    auto colour_of = [](const NSVGpaint& p, float opacity) {
        auto rgba = [](unsigned v) { return Rgba{(unsigned char)(v & 255), (unsigned char)(v >> 8 & 255), (unsigned char)(v >> 16 & 255), (unsigned char)(v >> 24 & 255)}; };
        Rgba c = rgba(p.type == NSVG_PAINT_COLOR ? p.color : 0xff000000u);
        if (p.type != NSVG_PAINT_COLOR && p.gradient && p.gradient->nstops > 0) {
            int sum[4] = {0, 0, 0, 0};
            const int n = p.gradient->nstops;
            for (int i = 0; i < n; ++i) { const Rgba s = rgba(p.gradient->stops[i].color); sum[0] += s.r; sum[1] += s.g; sum[2] += s.b; sum[3] += s.a; }
            c = Rgba{(unsigned char)(sum[0] / n), (unsigned char)(sum[1] / n), (unsigned char)(sum[2] / n), (unsigned char)(sum[3] / n)};
        }
        if (opacity <= 0.f) c.a = 0;
        return c;
    };
    auto apart = [](const Rgba& a, const Rgba& b) { const int r = a.r - b.r, g = a.g - b.g, l = a.b - b.b; return r * r + g * g + l * l; };

    std::vector<Ink> inks;
    std::vector<std::pair<size_t, ExPolygons>> runs;   // neighbours of one colour together: ink, outline
    for (ExPolygonsWithId& s : drawn) {
        const size_t n = s.id / 2;
        if (n >= shapes.size() || s.expoly.empty()) continue;
        const Rgba c = colour_of(s.id % 2 ? shapes[n]->stroke : shapes[n]->fill, shapes[n]->opacity);
        if (c.a == 0) continue;   // nothing of it is seen
        size_t k = 0;
        while (k < inks.size() && apart(inks[k].colour, c) > 600) ++k;
        if (k == inks.size()) inks.push_back({c, {}, 0});
        if (runs.empty() || runs.back().first != k) runs.emplace_back(k, ExPolygons());
        append(runs.back().second, std::move(s.expoly));
    }
    ExPolygons over;
    for (auto run = runs.rbegin(); run != runs.rend(); ++run) {
        const ExPolygons shape = union_ex(run->second);
        append(inks[run->first].seen, over.empty() ? shape : diff_ex(shape, over));
        append(over, shape);
        over = union_ex(over);
    }
    auto tidy = [&](Ink& ink) {
        ink.seen = union_ex(ink.seen);
        // hairs left where two edges nearly meet
        ink.seen.erase(std::remove_if(ink.seen.begin(), ink.seen.end(), [&](const ExPolygon& e) { return e.area() < least; }), ink.seen.end());
        ink.area = 0;
        for (const ExPolygon& e : ink.seen) ink.area += e.area();
    };
    for (Ink& ink : inks) tidy(ink);
    inks.erase(std::remove_if(inks.begin(), inks.end(), [](const Ink& i) { return i.seen.empty(); }), inks.end());
    while (inks.size() > std::max<size_t>(most, 1)) {
        size_t a = 0, b = 1;
        for (size_t i = 0; i < inks.size(); ++i)
            for (size_t j = i + 1; j < inks.size(); ++j)
                if (apart(inks[i].colour, inks[j].colour) < apart(inks[a].colour, inks[b].colour)) { a = i; b = j; }
        if (inks[b].area > inks[a].area) inks[a].colour = inks[b].colour;
        append(inks[a].seen, std::move(inks[b].seen));
        inks.erase(inks.begin() + b);
        tidy(inks[a]);
    }
    for (Ink& ink : inks) Emboss::heal_expolygons(ink.seen);
    return inks;
}

// Text in a font, or the drawing of an SVG file, as a solid: the outlines are the desktop's own (its emboss tools), made
// into a mesh of even thickness. It lies in x and y, to be read from above, centred on its middle; one unit across each
// way (like the forms of add_made_shape, so that a transform gives it its size), or `size` mm when that is given.
// Everything in a drawing is one outline: its colours don't matter, only what is filled or has a line round it. With
// `inks` (the most colours there may be) each colour is a solid of its own as well, beside `out` ("….1.stl" and so on) and
// in the same frame, so that together they are the whole; `leave` names colours ("#RRGGBB") that are left out of it all.
// With `look` nothing is written: the answer only says which colours there are.
// Request: {text, font:"<path>", gap?: room between letters in % of their height, align?: 0 left, 1 middle, 2 right,
//  bold?: mm added all round, out} or {svg:"<path>", out, inks?, leave?:["#RRGGBB"…], look?}, either with size?:[x, y, z]
// Answer: {path, w, h, triangles, missing}: how wide and tall it is in mm (text 10 mm high; a drawing as its file says),
// and the characters the font doesn't have; with `inks` also inks:[{colour, share: of the drawing, path}…].
FN(artMesh)(JNIEnv* env, jobject, jstring jreq)
{
    std::string path;
    std::vector<std::string> more;
    try {
        json req = json::parse(jstr(env, jreq));
        ExPolygons shape;
        std::vector<Ink> inks;
        double scale = 1;
        std::string missing;
        if (req.contains("svg")) {
            NSVGimage_ptr image = nsvgParseFromFile(req["svg"].get<std::string>());
            if (!image || !image->shapes) return out(env, err("There is nothing to draw in this file. Text in it has to be turned into paths first."));
            // it only widens what it is given
            Vec2f lo = Vec2f::Constant(std::numeric_limits<float>::max()), hi = -lo;
            bounds(*image, lo, hi);
            const double across = std::max<double>(std::max(hi.x() - lo.x(), hi.y() - lo.y()), 1e-3);
            // curves to 1/1500 of the drawing, whatever unit it was made in
            const double fine = across / 1500. / SCALING_FACTOR;
            NSVGLineParams params{fine * fine};
            ExPolygonsWithIds drawn = create_shape_with_ids(*image, params);
            if (req.contains("inks")) {
                const double hair = across / 700. / SCALING_FACTOR;
                inks = drawing_inks(*image, std::move(drawn), hair * hair, req["inks"].get<size_t>());
                double all = 0;
                for (const Ink& i : inks) all += i.area;
                if (req.value("look", false)) {
                    json said = json::array();
                    for (const Ink& i : inks) said.push_back({{"colour", hex_colour(i.colour)}, {"share", i.area / all}});
                    return out(env, json{{"ok", true}, {"inks", said}});
                }
                std::set<std::string> leave;
                if (req.contains("leave")) for (const json& c : req["leave"]) leave.insert(c.get<std::string>());
                inks.erase(std::remove_if(inks.begin(), inks.end(), [&](const Ink& i) { return leave.count(hex_colour(i.colour)) > 0; }), inks.end());
                for (const Ink& i : inks) append(shape, i.seen);
            } else
                for (ExPolygonsWithId& s : drawn) append(shape, std::move(s.expoly));
            shape = union_ex(shape);
            Emboss::heal_expolygons(shape);
            scale = SCALING_FACTOR;
        } else {
            const std::string text = req.at("text").get<std::string>();
            std::unique_ptr<Emboss::FontFile> file = Emboss::create_font_file(req.at("font").get<std::string>().c_str());
            if (!file || file->infos.empty()) return out(env, err("This font can't be read"));
            Emboss::FontFileWithCache font(std::move(file));
            FontProp prop(10.f);
            const int align = req.value("align", 1);
            prop.align.first = align == 0 ? FontProp::HorizontalAlign::left : align == 2 ? FontProp::HorizontalAlign::right : FontProp::HorizontalAlign::center;
            const double gap = std::clamp(req.value("gap", 0.), -50., 300.);
            if (gap != 0) prop.char_gap = int(std::lround(gap / 100. * font.font_file->infos.front().unit_per_em));
            const std::wstring known = boost::nowide::widen(Emboss::create_range_text(text, *font.font_file, 0));
            std::wstring lacks;
            for (wchar_t c : boost::nowide::widen(text))
                if (c > L' ' && known.find(c) == std::wstring::npos && lacks.find(c) == std::wstring::npos) lacks += c;
            missing = boost::nowide::narrow(lacks);
            shape = Emboss::text2shapes(font, text.c_str(), prop).expolygons;
            scale = Emboss::get_text_shape_scale(prop, *font.font_file);
            // heavier letters, for a font that comes in one weight
            const double bold = std::clamp(req.value("bold", 0.), 0., 2.);
            if (bold > 0 && !shape.empty()) { shape = union_ex(offset_ex(shape, float(bold / scale))); Emboss::heal_expolygons(shape); }
        }
        if (shape.empty())
            return out(env, json{{"ok", false}, {"missing", missing}, {"error", missing.empty() ? "There is nothing to print in this" : "This font doesn't have these characters: " + missing}});
        const BoundingBox bb = get_extents(shape);
        const double w = bb.size().x() * scale, h = bb.size().y() * scale;
        if (!(w > 1e-6) || !(h > 1e-6)) return out(env, err("There is nothing to print in this"));
        for (ExPolygon& e : shape) e.translate(-bb.center());
        indexed_triangle_set its = Emboss::polygons2model(shape, Emboss::ProjectZ(1.));
        const auto box = bounding_box(its);
        const Vec3f lo = box.min.cast<float>(), hi = box.max.cast<float>();
        Vec3f to(1.f, 1.f, 1.f);
        if (req.contains("size")) for (int i = 0; i < 3; ++i) to[i] = std::max(0.01f, req["size"].at(i).get<float>());
        auto put = [&](indexed_triangle_set& one) {
            for (Vec3f& v : one.vertices) v = ((v - lo).cwiseQuotient(hi - lo) - Vec3f(0.5f, 0.5f, 0.5f)).cwiseProduct(to);
            its_remove_degenerate_faces(one);
        };
        put(its);
        if (its.indices.size() > 400000) return out(env, err("This drawing is too detailed for a phone"));
        path = req.at("out").get<std::string>();
        if (!its_write_stl_binary(path.c_str(), "art", its)) throw Slic3r::RuntimeError("Couldn't write " + path);
        json parts = json::array();
        double all = 0;
        for (const Ink& i : inks) all += i.area;
        for (Ink& i : inks) {
            for (ExPolygon& e : i.seen) e.translate(-bb.center());
            indexed_triangle_set one = Emboss::polygons2model(i.seen, Emboss::ProjectZ(1.));
            put(one);
            if (one.indices.empty()) continue;
            more.push_back(path.substr(0, path.rfind('.')) + "." + std::to_string(more.size() + 1) + ".stl");
            if (!its_write_stl_binary(more.back().c_str(), "art", one)) throw Slic3r::RuntimeError("Couldn't write " + more.back());
            parts.push_back({{"colour", hex_colour(i.colour)}, {"share", i.area / all}, {"path", more.back()}});
        }
        return out(env, json{{"ok", true}, {"path", path}, {"w", w}, {"h", h}, {"triangles", its.indices.size()}, {"missing", missing}, {"inks", parts}});
    } catch (const std::exception& e) {
        LOGE("artMesh: %s", e.what());
        boost::system::error_code ec;
        for (const std::string& one : more) fs::remove(one, ec);
        if (!path.empty()) fs::remove(path, ec);
        return out(env, err(e.what()));
    }
}

// The mesh with every edge longer than `most` (as `length` measures it) halved until none is: both sides of an edge decide
// alike and share its middle, so it stays closed.
indexed_triangle_set finer(indexed_triangle_set its, const std::function<double(const Vec3f&, const Vec3f&)>& length, double most, size_t limit)
{
    for (int pass = 0; pass < 14; ++pass) {
        std::map<std::pair<int, int>, int> middles;
        std::vector<Vec3i32> next;
        next.reserve(its.indices.size() * 2);
        auto middle = [&](int a, int b) {
            if (!(length(its.vertices[a], its.vertices[b]) > most)) return -1;
            const auto key = std::minmax(a, b);
            auto [at, fresh] = middles.try_emplace({key.first, key.second}, int(its.vertices.size()));
            if (fresh) its.vertices.push_back((its.vertices[key.first] + its.vertices[key.second]) * 0.5f);
            return at->second;
        };
        for (const Vec3i32 t : its.indices) {
            const int m[3] = {middle(t[0], t[1]), middle(t[1], t[2]), middle(t[2], t[0])};
            const int cut = (m[0] >= 0) + (m[1] >= 0) + (m[2] >= 0);
            if (cut == 0) next.push_back(t);
            else if (cut == 3) {
                next.emplace_back(t[0], m[0], m[2]); next.emplace_back(m[0], t[1], m[1]);
                next.emplace_back(m[2], m[1], t[2]); next.emplace_back(m[0], m[1], m[2]);
            } else for (int k = 0; k < 3; ++k) {
                const int a = t[k], b = t[(k + 1) % 3], c = t[(k + 2) % 3], ab = m[k], bc = m[(k + 1) % 3], ca = m[(k + 2) % 3];
                if (cut == 1 && ab >= 0) { next.emplace_back(a, ab, c); next.emplace_back(ab, b, c); break; }
                if (cut == 2 && ca < 0) { next.emplace_back(ab, b, bc); next.emplace_back(a, ab, bc); next.emplace_back(a, bc, c); break; }
            }
        }
        const bool same = middles.empty();
        its.indices = std::move(next);
        if (same || its.indices.size() > limit) break;
    }
    return its;
}

// Lays text or a drawing (see artMesh) along the surface of a model instead of flat on one face of it. It goes along the line
// round the model at the height of its middle, as the letters of the desktop's text do, but bends each letter with the
// surface, and up and down follows that too, so it is equally deep or raised all over.
// Request: {path | paths[], object?, xf[9], file, m[9], at[3] (as in a made shape, the text lying flat), lift: how far its middle
//  is out of the surface in mm, out:"<path>", show?:"<path>", top?}: `show` is written with nothing further out than `top` mm.
// Answer: {m[9], at[3]}: what puts the mesh in `out`, one unit across, into the frame of the model, and `seat` {m, at}: the text
// lying flat where the surface was met. {kind:"long", way} when the way round the model is shorter than the text.
FN(wrapArt)(JNIEnv* env, jobject, jstring jreq)
{
    std::vector<std::string> written;
    try {
        json req = json::parse(jstr(env, jreq));
        Model model;
        FileCache files;
        ModelObject* mo = load_merged(model, sources_of(req), req.value("object", -1), files);
        const Matrix3d xf = read_xf(req);
        Matrix3d m;
        Vec3d at;
        for (int i = 0; i < 9; ++i) m(i / 3, i % 3) = req.at("m").at(i).get<double>();
        for (int i = 0; i < 3; ++i) at(i) = req.at("at").at(i).get<double>();
        const double lift = req.value("lift", 0.);
        TriangleMesh art;
        if (!art.ReadSTLFile(req.at("file").get<std::string>().c_str()) || art.empty()) throw Slic3r::RuntimeError("Couldn't read the text");

        // as it is printed: which way the text runs, up it, out of the face, and its size each way
        const Matrix3d real = xf * m;
        const Vec3d size = real.colwise().norm().transpose(), middle = xf * at;
        if (!(size.minCoeff() > 1e-6)) throw Slic3r::RuntimeError("This text is flat");
        const Vec3d X = real.col(0) / size.x(), Y = real.col(1) / size.y(), N = real.col(2) / size.z();
        // The line it follows is cut across the text's own up; level text on a leaning face (a tapered cup) goes round level.
        Vec3d A = Y;
        if (std::abs(X.z()) < 0.02 && std::abs(N.z()) < 0.9) A = Vec3d(0., 0., Y.z() < 0. ? -1. : 1.);
        const Vec3d B = (N - N.dot(A) * A).normalized();
        const double along = N.dot(B), up = N.dot(A);
        // the model in the axes the text sees: along it, out towards the reader, and up
        Matrix3d local;
        local.row(0) = X.transpose(); local.row(1) = B.transpose(); local.row(2) = A.transpose();
        const Matrix3d back = (local * xf).inverse();
        indexed_triangle_set body;
        for (const ModelVolume* v : mo->volumes) {
            if (!v->is_model_part()) continue;
            Transform3d t = Transform3d::Identity();
            t.linear() = local * xf;
            t.translation() = -(local * middle);
            t = t * v->get_matrix();
            indexed_triangle_set part = v->mesh().its;
            for (Vec3f& p : part.vertices) p = (t * p.cast<double>()).cast<float>();
            if (t.linear().determinant() < 0.) for (Vec3i32& f : part.indices) std::swap(f[1], f[2]);
            its_merge(body, part);
        }
        if (body.indices.empty()) throw Slic3r::RuntimeError("This model has no surface to follow");
        const auto tree = AABBTreeIndirect::build_aabb_tree_over_indexed_triangle_set(body.vertices, body.indices);
        const auto box = bounding_box(body);
        const double far = (box.max - box.min).cast<double>().norm() + middle.norm() + size.norm() + 10.;
        std::vector<igl::Hit<float>> hits;
        // how far the surface that looks outwards is from `p` along `dir`, the nearest of them if there are several
        auto reach = [&](const Vec3d& p, const Vec3d& dir, double most, double& found) {
            hits.clear();
            const Vec3d from = p - dir * far;
            AABBTreeIndirect::intersect_ray_all_hits(body.vertices, body.indices, tree, from, dir, hits);
            bool any = false;
            for (const auto& h : hits) {
                const Vec3i32& f = body.indices[h.id];
                const Vec3f& a = body.vertices[f[0]];
                const Vec3d n = (body.vertices[f[1]] - a).cross(body.vertices[f[2]] - a).cast<double>().normalized();
                const double t = double(h.t) - far;
                if (!(n.dot(dir) > 0.05) || std::abs(t) > most || any && std::abs(t) >= std::abs(found)) continue;
                found = t; any = true;
            }
            return any;
        };
        // where its middle meets the model, or the spot nearest to it where it hangs beside it
        Vec3d start = Vec3d::Zero();
        const Vec3d out_of = Vec3d(0., along, up);
        double t = 0.;
        if (reach(start, out_of, far, t)) start = out_of * t;
        else {
            size_t face = 0;
            Vec3f near;
            AABBTreeIndirect::squared_distance_to_indexed_triangle_set(body.vertices, body.indices, tree, Vec3f(0.f, 0.f, 0.f), face, near);
            start = near.cast<double>();
        }
        // the line round the model at that height, the one that passes closest
        Polygons lines;
        for (double off : {0., 0.01, -0.01, 0.2, -0.2}) {
            lines = slice_mesh(body, float(start.z() + off), MeshSlicingParams());
            lines.erase(std::remove_if(lines.begin(), lines.end(), [](const Polygon& p) { return p.size() < 3; }), lines.end());
            if (!lines.empty()) break;
        }
        const Vec2d here(start.x(), start.y());
        std::vector<Vec2d> way;
        double nearest = std::numeric_limits<double>::max(), begin = 0.;
        for (const Polygon& p : lines) {
            double walked = 0.;
            bool mine = false;
            for (size_t i = 0; i < p.size(); ++i) {
                const Vec2d a = unscaled(p.points[i]), d = unscaled(p.points[(i + 1) % p.size()]) - a;
                const double l = d.norm();
                if (l < 1e-9) continue;
                const double k = std::clamp((here - a).dot(d) / (l * l), 0., 1.), gap = (a + k * d - here).norm();
                if (gap < nearest - 1e-7) { nearest = gap; begin = walked + k * l; mine = true; }
                walked += l;
            }
            if (mine) { way.clear(); for (const Point& q : p.points) way.push_back(unscaled(q)); }
        }
        if (way.empty()) throw Slic3r::RuntimeError("There is no line round the model here for the text to follow");
        way.erase(std::unique(way.begin(), way.end(), [](const Vec2d& a, const Vec2d& b) { return (a - b).norm() < 1e-9; }), way.end());
        while (way.size() > 1 && (way.front() - way.back()).norm() < 1e-9) way.pop_back();
        std::vector<double> walked{0.};
        for (size_t i = 0; i < way.size(); ++i) walked.push_back(walked.back() + (way[(i + 1) % way.size()] - way[i]).norm());
        const double round = walked.back();
        if (size.x() > round) {
            char text[200];
            snprintf(text, sizeof text, "The text is %.0f mm long, and the way round the model is %.0f mm here. Make it smaller, or leave it flat.", size.x(), round);
            return out(env, json{{"ok", false}, {"kind", "long"}, {"way", round}, {"error", text}});
        }
        auto on_way = [&](double s) {
            s = std::fmod(s, round); if (s < 0.) s += round;
            const size_t i = std::min(size_t(std::upper_bound(walked.begin(), walked.end(), s) - walked.begin()), way.size()) - 1;
            const Vec2d &a = way[i], &b = way[(i + 1) % way.size()];
            return Vec2d(a + (b - a) * ((s - walked[i]) / std::max(walked[i + 1] - walked[i], 1e-12)));
        };
        // Corners and facets are rounded off over a stretch either side: letters turn with the surface, not from one facet to the next.
        const double soft = std::min(std::clamp(size.y() * 0.2, 0.5, 4.), round / 8.);
        double sense = 1.;
        // where the line is `s` mm along the text from its middle, and which way is out there
        auto spot = [&](double s) {
            const Vec2d run = (on_way(begin + sense * s + soft) - on_way(begin + sense * s - soft)) * sense;
            const double l = run.norm();
            const Vec2d dir = l > 1e-9 ? Vec2d(run / l) : Vec2d(1., 0.);
            return std::make_pair(on_way(begin + sense * s), Vec2d(-dir.y(), dir.x()));
        };
        // out is where the reader is: the text runs the way round that has it on its left
        if (spot(0.).second.y() < 0.) sense = -1.;

        // the colours of a drawing, in the frame of the whole
        std::vector<std::pair<indexed_triangle_set, std::string>> pieces;
        if (req.contains("pieces")) for (const json& piece : req["pieces"]) {
            TriangleMesh one;
            if (!one.ReadSTLFile(piece.at("file").get<std::string>().c_str()) || one.empty()) throw Slic3r::RuntimeError("Couldn't read a colour of the drawing");
            pieces.emplace_back(one.its, piece.at("out").get<std::string>());
        }
        indexed_triangle_set flat = art.its;
        const auto unit = bounding_box(flat);
        // fine enough for the bend not to show; coarser where that would be too much for a phone
        double most = std::clamp(size.y() / 12., 0.35, 1.5);
        indexed_triangle_set its;
        auto apart = [&](const Vec3f& a, const Vec3f& b) { return Vec3d((b - a).cast<double>().cwiseProduct(size)).norm(); };
        for (int k = 0; k < 6; ++k) {
            its = finer(flat, apart, most, 260000);
            if (its.indices.size() <= 260000 || k == 5) break;
            most *= 1.6;
        }
        if (its.indices.size() > 600000) return out(env, err("This is too detailed to follow a surface on a phone"));
        const double beyond = size.y() + 1.;
        std::map<std::pair<float, float>, std::array<Vec3d, 2>> seen;   // front and back of a letter meet the surface at the same spot
        auto surface = [&](const Vec3f& v) -> const std::array<Vec3d, 2>& {
            auto [it, fresh] = seen.try_emplace({v.x(), v.y()});
            if (fresh) {
                const auto [p, n] = spot(v.x() * size.x());
                const Vec3d dir(n.x(), n.y(), 0.);
                const double y = v.y() * size.y() * along;
                double gone = 0.;
                // past the end of the model it goes on as the surface was where it ended
                for (int k = 8; k >= 0; --k) if (reach(Vec3d(p.x(), p.y(), start.z() + y * k / 8.), dir, beyond, gone)) break;
                it->second = {Vec3d(p.x(), p.y(), start.z() + y) + dir * gone, dir * along + Vec3d(0., 0., up)};
            }
            return it->second;
        };
        auto bent = [&](const indexed_triangle_set& its, double top) {
            indexed_triangle_set r;
            r.indices = its.indices;
            r.vertices.reserve(its.vertices.size());
            for (const Vec3f& v : its.vertices) {
                const auto& s = surface(v);
                const double z = std::min(top, lift + (double(v.z()) - (unit.min.z() + unit.max.z()) / 2.) * size.z());
                r.vertices.push_back((back * (s[0] + s[1] * z + local * middle)).cast<float>());
            }
            if (m.determinant() < 0.) for (Vec3i32& f : r.indices) std::swap(f[1], f[2]);
            return r;
        };
        indexed_triangle_set whole = bent(its, std::numeric_limits<double>::max());
        const auto wide = bounding_box(whole);
        const Vec3d mid = (wide.min.cast<double>() + wide.max.cast<double>()) * 0.5, span = (wide.max.cast<double>() - wide.min.cast<double>()).cwiseMax(Vec3d(1e-4, 1e-4, 1e-4));
        auto put = [&](indexed_triangle_set mesh, const std::string& path) {
            for (Vec3f& v : mesh.vertices) v = (v.cast<double>() - mid).cwiseQuotient(span).cast<float>();
            its_remove_degenerate_faces(mesh);
            written.push_back(path);
            if (!its_write_stl_binary(path.c_str(), "art", mesh)) throw Slic3r::RuntimeError("Couldn't write " + path);
        };
        const size_t triangles = whole.indices.size();
        put(std::move(whole), req.at("out").get<std::string>());
        if (req.contains("show")) put(bent(its, req.value("top", 0.05)), req["show"].get<std::string>());
        for (const auto& [mesh, path] : pieces) put(bent(finer(mesh, apart, most, 600000), std::numeric_limits<double>::max()), path);

        // the same text lying flat where the line begins: what it is moved on from
        const auto [p, n] = spot(0.);
        const Vec3d run(n.y(), -n.x(), 0.), face = Vec3d(n.x(), n.y(), 0.) * along + Vec3d(0., 0., up);
        const Vec3d rise = Vec3d(0., 0., along) - Vec3d(n.x(), n.y(), 0.) * up;
        Matrix3d seat;
        seat.col(0) = run * size.x(); seat.col(1) = rise * size.y(); seat.col(2) = face * size.z();
        seat = back * seat;
        const Vec3d seat_at = back * (Vec3d(p.x(), p.y(), start.z()) + face * lift + local * middle);
        auto nine = [](const Matrix3d& a) { json j = json::array(); for (int i = 0; i < 9; ++i) j.push_back(a(i / 3, i % 3)); return j; };
        return out(env, json{{"ok", true}, {"triangles", triangles}, {"m", nine(Matrix3d(span.asDiagonal()))}, {"at", {mid.x(), mid.y(), mid.z()}},
                             {"seat", {{"m", nine(seat)}, {"at", {seat_at.x(), seat_at.y(), seat_at.z()}}}}});
    } catch (const std::exception& e) {
        LOGE("wrapArt: %s", e.what());
        boost::system::error_code ec;
        for (auto& path : written) fs::remove(path, ec);
        return out(env, err(e.what()));
    }
}

// A STEP file (CAD solids) turned into the meshes a slicer works with, the way the desktop does it:
// one mesh per solid, in the file's own places, with the desktop's default fineness (0.003 mm off the
// true surface, 0.5 rad between facets). A file that comes to more triangles than `most` that way is
// meshed again more coarsely until it fits: a phone has less room than a desktop. Every later step
// (cutting, painting, saving, slicing) works on the files written here, never on the STEP file again.
// Request: {path, out:"<path prefix>", most?} -> {ok, parts:[{path, name}], triangles, deflection}
FN(importStep)(JNIEnv* env, jobject, jstring jreq)
{
    std::vector<std::string> written;
    json result;
    try {
        json req = json::parse(jstr(env, jreq));
        const std::string prefix = req.at("out").get<std::string>();
        const size_t most = req.value("most", size_t(1500000));
        double used = 0.003;
        auto fineness = [&](Slic3r::Step& step, double& linear, double& angle, bool&) {
            for (int round = 0; round < 6; ++round) {
                if (step.get_triangle_num(linear, angle) <= most) break;
                linear *= 4.;
                angle = std::min(angle * 1.25, 1.0);
                step.clean_mesh_data();
            }
            used = linear;
            return 1;
        };
        Model model = Model::read_from_step(req.at("path").get<std::string>(), LoadStrategy::AddDefaultInstances, nullptr, nullptr, fineness, 0.003, 0.5, false);
        json parts = json::array();
        size_t triangles = 0;
        for (const ModelObject* mo : model.objects)
            for (const ModelVolume* v : mo->volumes) {
                TriangleMesh mesh = v->mesh();
                if (mesh.its.indices.empty()) continue;
                // the model is centred when it is read: the volumes' own places put them back together
                const Transform3d t = v->get_matrix();
                mesh.transform(t, t.linear().determinant() < 0);
                const std::string path = prefix + "_s" + std::to_string(parts.size() + 1) + ".stl";
                if (!its_write_stl_binary(path.c_str(), "step", mesh.its)) throw Slic3r::RuntimeError("Couldn't write " + path);
                written.push_back(path);
                triangles += mesh.its.indices.size();
                parts.push_back({{"path", path}, {"name", v->name}});
            }
        if (parts.empty()) throw Slic3r::RuntimeError("There is no solid in this file");
        result = json{{"ok", true}, {"parts", parts}, {"triangles", triangles}, {"deflection", used}};
    } catch (const std::exception& e) {
        LOGE("importStep: %s", e.what());
        result = err(e.what());
    } catch (...) {   // OCCT has exceptions of its own kind
        LOGE("importStep: the STEP reader gave up");
        result = err("The STEP reader couldn't make sense of this file");
    }
    if (!result.value("ok", false)) {
        boost::system::error_code ec;
        for (auto& path : written) fs::remove(path, ec);
    }
#ifdef M_PURGE
    mallopt(M_PURGE, 0);
#endif
    return out(env, result);
}

// One model for the viewer and what the app needs to know about it, as two entries appended to
// `res` at `at`: float[] triangles and String info. The triangles are a soup (9 floats each, mm,
// centred like the slicer centres the model); info is
// {name, parts:[{name, triangles, filament, settings:{}}], runs:[part, paint, count, …], paints:[k…], filament,
//  origin:[x,y,z], plate: which of its file's plates it stands on (-1: not said),
//  supports, seam, fuzzy: whether any of that is painted on it,
//  settings:{}, extras:[{name, kind, triangles, m[9], file, settings:{}}], ranges:[{from, to, settings:{}}],
//  layers:[z, height…]: layer heights drawn by hand on the desktop, empty for none}.
// The triangles of the printable parts come first, in runs that share a part and a painted colour
// (paint 0 = not painted, k = painted with the file's filament k); a painted part comes as the finer
// triangles the painting was stored in. After them come those of the volumes that aren't printed
// themselves (`extras`, in file order, `triangles` each): modifiers, negative parts, support blockers
// and enforcers, seam shapes (`kind`, see extra_kind); `m` is how the file turned and sized one (row-major
// 3×3), `file` which of the model's files it is from. `settings` are what the file gives the model,
// a part, a modifier or a height range (mm up from the plate) of its own, as Orca writes the values.
bool describe_object(JNIEnv* env, jobjectArray res, jsize at, ModelObject* mo, const FileFacts& facts)
{
    std::vector<float> soup;
    json parts = json::array(), runs = json::array(), extras = json::array(), ranges = json::array();
    std::vector<bool> painted((size_t)EnforcerBlockerType::ExtruderMax + 1, false);
    auto add = [&](const indexed_triangle_set& its, const Transform3d& t) {
        soup.reserve(soup.size() + its.indices.size() * 9);
        for (const auto& f : its.indices)
            for (int k = 0; k < 3; ++k) {
                const Vec3d p = t * its.vertices[f[k]].cast<double>();
                soup.push_back((float)p.x()); soup.push_back((float)p.y()); soup.push_back((float)p.z());
            }
    };
    auto emit = [&](const indexed_triangle_set& its, const Transform3d& t, int part, int paint) {
        if (its.indices.empty()) return;
        add(its, t);
        runs.push_back(part); runs.push_back(paint); runs.push_back(its.indices.size());
    };
    int part = 0;
    for (ModelVolume* v : mo->volumes) {
        if (!v->is_model_part()) continue;
        const Transform3d t = v->get_matrix();
        if (v->mmu_segmentation_facets.empty()) emit(v->mesh().its, t, part, 0);
        else {
            std::vector<indexed_triangle_set> by_state;
            v->mmu_segmentation_facets.get_facets(*v, by_state);
            for (size_t st = 0; st < by_state.size(); ++st) {
                if (by_state[st].indices.empty()) continue;
                emit(by_state[st], t, part, (int)st);
                if (st > 0 && st < painted.size()) painted[st] = true;
            }
        }
        int filament = 0;
        if (const ConfigOption* e = v->config.option("extruder")) filament = e->getInt();
        parts.push_back({{"name", v->name}, {"triangles", v->mesh().its.indices.size()}, {"filament", filament},
                         {"settings", own_settings(v->config, ssPart)}});
        ++part;
    }
    size_t extra = 0;
    for (ModelVolume* v : mo->volumes) {
        if (v->is_model_part()) continue;
        add(v->mesh().its, v->get_matrix());
        json m = json::array(); size_t file = 0;
        if (extra < facts.extras.size()) {
            const auto& [turn, object] = facts.extras[extra];
            for (int i = 0; i < 9; ++i) m.push_back(turn(i / 3, i % 3));
            if (object < facts.file_of.size()) file = facts.file_of[object];
        }
        ++extra;
        extras.push_back({{"name", v->name}, {"kind", extra_kind(*v)}, {"triangles", v->mesh().its.indices.size()}, {"m", m}, {"file", file},
                          {"settings", v->is_modifier() ? own_settings(v->config, ssModifier) : json::object()}});
    }
    for (const auto& [range, config] : mo->layer_config_ranges)
        ranges.push_back({{"from", range.first}, {"to", range.second}, {"settings", own_settings(config, ssRange)}});
    json paints = json::array();
    for (size_t st = 1; st < painted.size(); ++st) if (painted[st]) paints.push_back(st);
    // painting that doesn't show as a colour: supports, seam, fuzzy skin
    bool marked[pkCount] = {};
    for (const ModelVolume* v : mo->volumes)
        if (v->is_model_part())
            for (int kind = 0; kind < pkCount; ++kind) marked[kind] |= !annotation(*v, kind).empty();
    json info = {{"name", mo->name}, {"parts", parts}, {"runs", runs}, {"paints", paints}, {"filament", facts.filament},
                       {"origin", {facts.origin.x(), facts.origin.y(), facts.origin.z()}}, {"plate", facts.plate},
                       {"supports", marked[pkSupport]}, {"seam", marked[pkSeam]}, {"fuzzy", marked[pkFuzzy]},
                       {"settings", own_settings(mo->config, ssModel)}, {"extras", extras}, {"ranges", ranges}, {"layers", facts.layers}};
    if (facts.assembled) {
        json m = json::array(), t = json::array();
        for (int i = 0; i < 9; ++i) m.push_back(facts.stance.linear()(i / 3, i % 3));
        for (int i = 0; i < 3; ++i) t.push_back(facts.stance.translation()(i));
        info["stance"] = {{"m", m}, {"t", t}, {"placed", facts.stance_as_placed}};
    }
    jfloatArray tri = env->NewFloatArray((jsize)soup.size());
    if (!tri) return false;
    env->SetFloatArrayRegion(tri, 0, (jsize)soup.size(), soup.data());
    env->SetObjectArrayElement(res, at, tri);
    env->SetObjectArrayElement(res, at + 1, out(env, info));
    env->DeleteLocalRef(tri);
    return true;
}

// How many models of a file have layer heights drawn by hand. They come with each model (see describe_object), but
// not when several models are read as one.
int hand_made_profiles(const Model& model)
{
    int profiles = 0;
    for (const ModelObject* mo : model.objects) if (!mo->layer_height_profile.empty()) ++profiles;
    return profiles;
}

// The settings a model, a part or a modifier can be given of its own (see scope_takes), for the app
// to offer: {model:[key…], part:[key…]}. A modifier takes what a part takes, a height range too.
FN(ownKeys)(JNIEnv* env, jobject)
{
    json model = json::array(), part = json::array();
    for (const std::string& key : static_keys(false))
        if (scope_takes(ssPart, key) && print_config_def.get(key)) { part.push_back(key); model.push_back(key); }
    for (const std::string& key : static_keys(true))
        if (scope_takes(ssModel, key) && !static_keys(false).count(key) && print_config_def.get(key)) model.push_back(key);
    return out(env, json{{"model", model}, {"part", part}});
}

// The models in a set of files (`jpaths`, one per line). `pick` = -1: everything as one model, the
// files being its parts. `pick` = k: the k-th object of the first file (with any further files as
// added parts). `pick` = -2: every object of the first file on its own.
// Returns [String facts, float[] triangles, String info, (triangles, info)…], one pair per model
// (see describe_object), with facts = {objects: how many the first file holds, colours:["#RRGGBB"…]:
// the filament colours the project was saved with, profiles: how many of its models have a
// layer-height profile made by hand, plates:[name…]: the plates of a project
// that has several, plateOwn:[{config:{}, locked}…]: what each plate of the file has of its own (see
// PLATE_KEYS), also when there is only the one}. Null when nothing could be read.
extern "C" JNIEXPORT jobjectArray JNICALL Java_app_orcamobile_core_OrcaCore_loadModels(JNIEnv* env, jobject, jstring jpaths, jint pick)
{
    try {
        const std::vector<std::string> paths = split_lines(jstr(env, jpaths));
        const std::vector<std::string> shapes = model_files(paths);
        FileCache files;
        if (shapes.empty()) return nullptr;
        const Model& first = read_file(shapes.front(), files);
        const int count = (int)first.objects.size();
        std::vector<std::string> colours;
        for (const std::string& path : shapes) {
            colours = file_colours(path);
            if (!colours.empty()) break;
        }
        std::vector<int> picks;
        if (pick == -2) for (int i = 0; i < count; ++i) picks.push_back(i);
        else picks.push_back(pick);

        jobjectArray res = env->NewObjectArray((jsize)(1 + 2 * picks.size()), env->FindClass("java/lang/Object"), nullptr);
        // the names of the file's plates, when it has more than one: its models say which they stand on
        json plates = json::array();
        const FilePlates& of_file = file_plates(shapes.front(), files);
        if (of_file.names.size() > 1) for (const std::string& name : of_file.names) plates.push_back(name);
        json own = json::array();
        for (size_t k = 0; k < of_file.own.size(); ++k) own.push_back({{"config", of_file.own[k]}, {"locked", bool(of_file.locked[k])}});
        env->SetObjectArrayElement(res, 0, out(env, json{{"objects", count}, {"colours", colours}, {"profiles", hand_made_profiles(first)}, {"plates", plates}, {"plateOwn", own}}));
        jsize at = 1;
        for (int k : picks) {
            Model model;
            FileFacts facts;
            ModelObject* mo = nullptr;
            // an empty object among several is skipped: its two entries stay null
            try { mo = load_merged(model, paths, k, files, &facts); }
            catch (const std::exception& e) { if (picks.size() == 1) throw; LOGE("loadModels: object %d: %s", k, e.what()); }
            if (mo && !describe_object(env, res, at, mo, facts)) return nullptr;
            at += 2;
        }
        return res;
    } catch (const std::exception& e) {
        LOGE("loadModels: %s", e.what());
        return nullptr;
    }
}

// Orca's auto-orientation. `jpaths`: the model's files, one per line, and `pick` as in loadModels;
// `jrot` is the object's current row-major 3x3 transform (rotation and scale). Returns it with the
// new rotation applied on top.
// The mesh auto-orient judges. Parts of one model rest on or run into each other, and the faces between them end up
// inside the print. Left in, the underside of a part that sits on another counts as an overhang, and a flat two-colour
// sign gets stood on its edge to avoid it. So faces that another part covers are left out; a face only partly covered stays.
static TriangleMesh outer_mesh(const ModelObject& mo)
{
    struct Part { indexed_triangle_set its; AABBTreeIndirect::Tree3f tree; BoundingBoxf3 box; };
    std::vector<Part> parts;
    for (const ModelVolume* v : mo.volumes) {
        if (!v->is_model_part()) continue;
        TriangleMesh m(v->mesh());
        m.transform(v->get_matrix());
        Part part;
        part.its.vertices = m.its.vertices;
        part.its.indices = m.its.indices;
        if (part.its.indices.empty()) continue;
        for (const stl_vertex& at : part.its.vertices) part.box.merge(at.cast<double>());
        part.tree = AABBTreeIndirect::build_aabb_tree_over_indexed_triangle_set(part.its.vertices, part.its.indices);
        parts.push_back(std::move(part));
    }
    if (parts.size() < 2) return mo.mesh();

    // inside a closed part = a ray from the point leaves through its surface an odd number of times
    const Vec3d ray = Vec3d(0.5377, 0.2913, 0.7911).normalized();
    std::vector<igl::Hit<float>> hits;
    auto inside = [&](const Part& part, const Vec3d& at) {
        if (!part.box.contains(at)) return false;
        hits.clear();
        AABBTreeIndirect::intersect_ray_all_hits(part.its.vertices, part.its.indices, part.tree, at, ray, hits);
        return hits.size() % 2 == 1;
    };

    const double step = 0.05;   // just off the face, on its outer side: closer than any gap a print would keep open
    indexed_triangle_set outer;
    for (size_t i = 0; i < parts.size(); ++i) {
        const indexed_triangle_set& its = parts[i].its;
        const int first = int(outer.vertices.size());
        outer.vertices.insert(outer.vertices.end(), its.vertices.begin(), its.vertices.end());
        for (const stl_triangle_vertex_indices& tri : its.indices) {
            const Vec3d a = its.vertices[tri[0]].cast<double>(), b = its.vertices[tri[1]].cast<double>(), c = its.vertices[tri[2]].cast<double>();
            Vec3d normal = (b - a).cross(c - a);
            const double length = normal.norm();
            bool covered = false;
            if (length > 1e-9) {
                const Vec3d off = normal * (step / length);
                const Vec3d mid = (a + b + c) / 3.;
                for (size_t j = 0; j < parts.size() && !covered; ++j) {
                    if (j == i || !inside(parts[j], mid + off)) continue;
                    covered = true;
                    for (const Vec3d* corner : { &a, &b, &c })
                        if (!inside(parts[j], mid + (*corner - mid) * 0.9 + off)) { covered = false; break; }
                }
            }
            if (!covered) outer.indices.emplace_back(tri[0] + first, tri[1] + first, tri[2] + first);
        }
    }
    if (outer.indices.empty()) return mo.mesh();
    return TriangleMesh(std::move(outer));
}

extern "C" JNIEXPORT jfloatArray JNICALL Java_app_orcamobile_core_OrcaCore_autoOrient(JNIEnv* env, jobject, jstring jpaths, jint pick, jfloatArray jrot)
{
    try {
        Model model;
        FileCache files;
        ModelObject* mo = load_merged(model, split_lines(jstr(env, jpaths)), pick, files);
        jfloat r[9];
        env->GetFloatArrayRegion(jrot, 0, 9, r);
        Matrix3d R;
        for (int i = 0; i < 9; ++i) R(i / 3, i % 3) = r[i];
        Transform3d t = Transform3d::Identity();
        t.linear() = R;

        orientation::OrientMesh om;
        om.mesh = outer_mesh(*mo);
        om.mesh.transform(t);
        om.name = mo->name;
        om.overhang_angle = 30;
        orientation::OrientMeshs items{om};

        // The desktop "minimise support area" preset (OrientJob.cpp).
        orientation::OrientParams p;
        p.TAR_A = 0.015f; p.TAR_B = 0.177f; p.RELATIVE_F = 20; p.CONTOUR_F = 0.5f; p.BOTTOM_F = 2.5f; p.BOTTOM_HULL_F = 0.1f;
        p.TAR_C = 0.1f; p.TAR_D = 1; p.TAR_E = 0.0115f; p.FIRST_LAY_H = 0.2f; p.VECTOR_TOL = -0.00083f; p.NEGL_FACE_SIZE = 0.01f;
        p.ASCENT = -0.5f; p.PLAFOND_ADV = 0.0599f; p.CONTOUR_AMOUNT = 0.0182427f; p.OV_H = 2.574f; p.height_offset = 2.3728f;
        p.height_log = 0.041375f; p.height_log_k = 1.9325457f; p.LAF_MAX = 0.999f; p.LAF_MIN = 0.97f; p.TAR_LAF = 0.001f;
        p.TAR_PROJ_AREA = 0.1f; p.BOTTOM_MIN = 0.1f; p.BOTTOM_MAX = 2000; p.height_to_bottom_hull_ratio_MIN = 1;
        p.BOTTOM_HULL_MAX = 2000; p.APPERANCE_FACE_SUPP = 3; p.overhang_angle = 60.f; p.use_low_angle_face = true;
        p.min_volume = false; p.parallel = false;
        p.progressind = [](unsigned, std::string) {};
        p.stopcondition = [] { return false; };
        orientation::orient(items, {}, p);

        Matrix3d n = items[0].rotation_matrix * R;
        jfloat o[9];
        for (int i = 0; i < 9; ++i) o[i] = (jfloat)n(i / 3, i % 3);
        jfloatArray a = env->NewFloatArray(9);
        env->SetFloatArrayRegion(a, 0, 9, o);
        return a;
    } catch (const std::exception& e) {
        LOGE("autoOrient: %s", e.what());
        return nullptr;
    }
}

// ---------------------------------------------------------------- measuring
//
// What was tapped on a model, by Orca's own measuring (Measure.hpp): a corner, a straight or round edge or a face, and how far
// and at what angle two of them are. It is worked out afresh for every question; only the meshes stay ready for the next one.

struct MeasuredPart {
    indexed_triangle_set its;                      // sized and turned as in the view
    std::vector<Vec3i32> neighbours;
    AABBTreeIndirect::Tree3f tree;
    std::unique_ptr<Measure::Measuring> facts;
};
struct MeasuredModel { std::string key; std::vector<MeasuredPart> parts; };

std::vector<std::shared_ptr<MeasuredModel>> g_measured;   // the last used comes last

std::shared_ptr<MeasuredModel> measured_model(const json& pick)
{
    auto& ready = g_measured;
    const std::string key = pick.at("key").get<std::string>();
    for (size_t i = 0; i < ready.size(); ++i)
        if (ready[i]->key == key) { std::rotate(ready.begin() + i, ready.begin() + i + 1, ready.end()); return ready.back(); }
    Model model; FileCache files;
    ModelObject* mo = add_plate_object(model, pick.at("object"), 1, files);
    Transform3d turn = Transform3d::Identity();
    for (int i = 0; i < 9; ++i) turn.linear()(i / 3, i % 3) = pick.at("m").at(i).get<double>();
    auto made = std::make_shared<MeasuredModel>();
    made->key = key;
    size_t triangles = 0;
    for (const ModelVolume* v : mo->volumes) if (v->is_model_part()) triangles += v->mesh().its.indices.size();
    if (triangles > 1500000) throw Slic3r::RuntimeError("This model has too many triangles to be measured on a phone");
    for (const ModelVolume* v : mo->volumes) {
        if (!v->is_model_part()) continue;
        const Transform3d t = turn * v->get_matrix();
        MeasuredPart p;
        p.its = v->mesh().its;
        its_transform(p.its, t, t.linear().determinant() < 0);
        its_merge_vertices(p.its);
        if (p.its.indices.empty()) continue;
        p.neighbours = its_face_neighbors(p.its);
        p.tree  = AABBTreeIndirect::build_aabb_tree_over_indexed_triangle_set(p.its.vertices, p.its.indices);
        p.facts = std::make_unique<Measure::Measuring>(p.its);
        made->parts.push_back(std::move(p));
    }
    if (ready.size() >= 3) ready.erase(ready.begin());
    ready.push_back(made);
    return made;
}

struct Picked {
    Measure::SurfaceFeature feature{Vec3d::Zero()};   // in the view
    double area = 0;
    std::vector<Vec3d> triangles;                     // of a face, for the view to light up
};

// What lies under a finger at `at`, that comes down within `near` mm of where it was meant.
Picked picked_feature(const MeasuredModel& model, const Vec3d& at, const Vec3d& place, double near)
{
    using namespace Measure;
    const MeasuredPart* part = nullptr;
    size_t face = 0; double best = std::numeric_limits<double>::max();
    for (const MeasuredPart& p : model.parts) {
        size_t f = 0; Vec3f on;
        const double d = AABBTreeIndirect::squared_distance_to_indexed_triangle_set(p.its.vertices, p.its.indices, p.tree, Vec3f(at.cast<float>()), f, on);
        if (d >= 0 && d < best) { best = d; face = f; part = &p; }
    }
    if (!part) throw Slic3r::RuntimeError("There is nothing to measure here");
    const Transform3d still = Transform3d::Identity();
    auto plane_of = [&](size_t f) { return part->facts->get_feature(f, at, still, true); };
    const std::optional<SurfaceFeature> plane = plane_of(face);
    if (!plane) throw Slic3r::RuntimeError("There is nothing to measure here");
    const int number = int(plane->get_value());
    const std::vector<SurfaceFeature>& own = part->facts->get_plane_features(number);
    // sorted, and with some of them in it twice
    std::vector<int> facets = part->facts->get_plane_triangle_indices(number);
    facets.erase(std::unique(facets.begin(), facets.end()), facets.end());

    std::optional<SurfaceFeature> found;
    // The wall of a hole or a post is made of narrow strips. Their edges mean nothing: the circle they end at does.
    if (facets.size() <= 64) {
        std::set<int> beside;
        for (int f : facets) for (int k = 0; k < 3; ++k) {
            const int n = part->neighbours[f][k];
            if (n < 0) continue;
            if (const auto q = plane_of(n)) if (int(q->get_value()) != number) beside.insert(int(q->get_value()));
        }
        double nearest = std::numeric_limits<double>::max();
        for (int q : beside)
            for (const SurfaceFeature& c : part->facts->get_plane_features(q)) {
                if (c.get_type() != SurfaceFeatureType::Circle) continue;
                const auto [middle, radius, normal] = c.get_circle();
                auto on_it = [&, m = middle, r = radius, n = normal](const Vec3d& p) {
                    const Vec3d d = p - m;
                    return std::abs(d.dot(n)) < 0.02 + 0.002 * r && std::abs(d.norm() - r) < 0.01 + 0.01 * r;
                };
                for (const SurfaceFeature& e : own) {
                    if (e.get_type() != SurfaceFeatureType::Edge) continue;
                    const auto [a, b] = e.get_edge();
                    if (!on_it(a) || !on_it(b) || (b - a).norm() > 0.8 * radius) continue;
                    const double d = std::abs((at - middle).dot(normal));
                    if (d < nearest) { nearest = d; found = c; }
                }
            }
    }
    if (!found) {
        double line = near, corner = near * 0.75;
        std::optional<SurfaceFeature> point;
        const SurfaceFeature tap(at);
        for (const SurfaceFeature& f : own) {
            if (f.get_type() == SurfaceFeatureType::Plane) continue;
            const MeasurementResult r = get_measurement(f, tap);
            if (r.distance_strict && r.distance_strict->dist < line) { line = r.distance_strict->dist; found = f; }
            if (f.get_type() == SurfaceFeatureType::Edge)
                for (const Vec3d& end : {f.get_pt1(), f.get_pt2()})
                    if ((end - at).norm() < corner) { corner = (end - at).norm(); point = SurfaceFeature(end); }
        }
        if (point) found = point;
    }
    Picked out;
    out.feature = found ? *found : *plane;
    if (!found) {
        const bool draw = facets.size() <= 6000;
        for (int f : facets) {
            const Vec3i32& i = part->its.indices[f];
            const Vec3d a = part->its.vertices[i[0]].cast<double>(), b = part->its.vertices[i[1]].cast<double>(), c = part->its.vertices[i[2]].cast<double>();
            out.area += (b - a).cross(c - a).norm() / 2;
            if (draw) for (const Vec3d& p : {a, b, c}) out.triangles.push_back(p + place);
        }
    }
    Transform3d t = Transform3d::Identity();
    t.translation() = place;
    out.feature.translate(t);
    // an edge and a face are measured by the edges the face has
    if (out.feature.get_type() == SurfaceFeatureType::Plane) {
        out.feature.world_plane_features = std::make_shared<std::vector<SurfaceFeature>>(own);
        for (SurfaceFeature& f : *out.feature.world_plane_features) f.translate(t);
    }
    return out;
}

// Where two straight pieces come nearest to each other. Orca looks at their ends only, and two that cross are near in between.
Measure::DistAndPoints between_edges(const std::pair<Vec3d, Vec3d>& a, const std::pair<Vec3d, Vec3d>& b)
{
    const Vec3d u = a.second - a.first, v = b.second - b.first, w = a.first - b.first;
    const double uu = u.dot(u), uv = u.dot(v), vv = v.dot(v), uw = u.dot(w), vw = v.dot(w), k = uu * vv - uv * uv;
    auto in = [](double x) { return std::clamp(x, 0., 1.); };
    double s = k > 1e-9 * uu * vv ? in((uv * vw - vv * uw) / k) : 0.;
    double t = vv > 0 ? in((uv * s + vw) / vv) : 0.;
    s = uu > 0 ? in((uv * t - uw) / uu) : 0.;
    const Vec3d p = a.first + s * u, q = b.first + t * v;
    return {(q - p).norm(), p, q};
}

// Request: {picks:[{key, object: a plate object without its shapes, m[9], t[3]: what takes its mesh into the view, at[3]: the
// spot in the view, near: how far beside a finger may be, in mm}, and maybe a second one]}; `key` stands for object and m.
// Answer: {features:[{type: point|edge|circle|plane, a[3], b[3], length?, radius?, area?, triangles?}…], distance?:{d, from, to},
// middles?:{the same, from the middle of a circle}, angle?: degrees, across?: between two edges that don't meet in one plane}.
// With no picks what is kept ready is let go.
FN(measure)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        using namespace Measure;
        const json req = json::parse(jstr(env, jreq));
        auto vec = [](const json& j) { return Vec3d(j.at(0).get<double>(), j.at(1).get<double>(), j.at(2).get<double>()); };
        auto arr = [](const Vec3d& v) { return json::array({v.x(), v.y(), v.z()}); };
        if (req.at("picks").empty()) { g_measured.clear(); return out(env, json{{"ok", true}}); }
        std::vector<Picked> found;
        for (const json& p : req.at("picks")) {
            const Vec3d place = vec(p.at("t"));
            found.push_back(picked_feature(*measured_model(p), vec(p.at("at")) - place, place, p.value("near", 1.)));
        }
        json features = json::array();
        for (const Picked& p : found) {
            const SurfaceFeature& f = p.feature;
            json j{{"a", arr(f.get_pt1())}, {"b", arr(f.get_pt2())}};
            switch (f.get_type()) {
            case SurfaceFeatureType::Point: j["type"] = "point"; break;
            case SurfaceFeatureType::Edge: j["type"] = "edge"; j["length"] = (f.get_pt2() - f.get_pt1()).norm(); break;
            case SurfaceFeatureType::Circle: j["type"] = "circle"; j["radius"] = f.get_value(); break;
            default:
                j["type"] = "plane"; j["area"] = p.area;
                j["triangles"] = json::array();
                for (const Vec3d& v : p.triangles) for (int k = 0; k < 3; ++k) j["triangles"].push_back(float(v[k]));
            }
            features.push_back(std::move(j));
        }
        json said{{"ok", true}, {"features", features}};
        if (found.size() == 2) {
            const SurfaceFeature &a = found[0].feature, &b = found[1].feature;
            auto put = [&](const char* name, const DistAndPoints& d) {
                if (std::isfinite(d.dist)) said[name] = {{"d", d.dist}, {"from", arr(d.from)}, {"to", arr(d.to)}};
            };
            const MeasurementResult r = get_measurement(a, b);
            std::optional<DistAndPoints> d = r.distance_strict ? r.distance_strict : r.distance_infinite;
            const bool edges = a.get_type() == SurfaceFeatureType::Edge && b.get_type() == SurfaceFeatureType::Edge;
            if (edges) d = between_edges(a.get_edge(), b.get_edge());
            if (d) put("distance", *d);
            const bool ca = a.get_type() == SurfaceFeatureType::Circle, cb = b.get_type() == SurfaceFeatureType::Circle;
            // what people want of two holes is how far their middles are
            if (ca || cb) {
                SurfaceFeature ma = ca ? SurfaceFeature(std::get<0>(a.get_circle())) : a, mb = cb ? SurfaceFeature(std::get<0>(b.get_circle())) : b;
                const MeasurementResult m = get_measurement(ma, mb);
                if (const auto& e = m.distance_strict ? m.distance_strict : m.distance_infinite) put("middles", *e);
            }
            if (r.angle && std::isfinite(r.angle->angle)) {
                said["angle"] = r.angle->angle * 180. / PI;
                if (edges && !r.angle->coplanar) said["across"] = true;
            } else if ((ca || a.get_type() == SurfaceFeatureType::Plane) && (cb || b.get_type() == SurfaceFeatureType::Plane)) {
                // a circle leans as the face it is on does
                const Vec3d n = ca ? a.get_pt2() : a.get_pt1(), m = cb ? b.get_pt2() : b.get_pt1();
                said["angle"] = std::acos(std::clamp(std::abs(n.normalized().dot(m.normalized())), 0., 1.)) * 180. / PI;
            }
        }
        return out(env, said);
    } catch (const std::exception& e) {
        LOGE("measure: %s", e.what());
        return out(env, err(e.what()));
    }
}

// Starts painting on one plate object. Request: its entry of a slice request (see add_plate_object)
// plus `filaments`, how many filament slots there are. Colours painted in its file come in as the
// slots they print with, so from here on a colour's number is its slot's.
FN(paintOpen)(JNIEnv* env, jobject, jstring jreq)
{
    try {
        std::lock_guard<std::mutex> lk(g_paint_mutex);
        g_paint.reset();
        const json req = json::parse(jstr(env, jreq));
        auto s = std::make_unique<PaintSession>();
        FileCache files;
        const int n = std::max(1, req.value("filaments", 1));
        s->object = add_plate_object(s->model, req, (size_t)n, files);
        const Transform3d instance = s->object->instances.front()->get_matrix();
        int own = 1;
        if (const ConfigOption* e = s->object->config.option("extruder")) own = std::clamp(e->getInt(), 1, n);
        size_t triangles = 0;
        for (ModelVolume* v : s->object->volumes) {
            if (!v->is_model_part()) continue;
            PaintPart p;
            p.volume  = v;
            p.to_part = v->get_matrix().inverse();
            p.place   = v->get_matrix().cast<float>();
            p.trafo   = instance * v->get_matrix();
            p.turn.linear() = p.trafo.linear();
            const indexed_triangle_set& its = v->mesh().its;
            p.tree = AABBTreeIndirect::build_aabb_tree_over_indexed_triangle_set(its.vertices, its.indices);
            p.slot = own;
            if (const ConfigOption* e = v->config.option("extruder")) if (e->getInt() >= 1) p.slot = std::min(e->getInt(), n);
            triangles += its.indices.size();
            s->parts.push_back(std::move(p));
        }
        json has = json::array();
        for (int kind = 0; kind < pkCount; ++kind) has.push_back(paint_has(*s, kind));
        const size_t parts = s->parts.size();
        g_paint = std::move(s);
        return out(env, json{{"ok", true}, {"parts", parts}, {"triangles", triangles}, {"has", has}});
    } catch (const std::exception& e) {
        LOGE("paintOpen: %s", e.what());
        return out(env, err(e.what()));
    }
}

// One step of painting, then the model as it looks after it (see paint_state).
// `jop`: {op, kind, tool, state, radius, angle, end}
//   op "show": nothing changes; `kind` is the paint to work on from now on (0 colour, 1 supports, 2 seam, 3 fuzzy skin)
//   op "stroke": the finger went along `jrays` (origin + direction per point, in the model's own frame) with
//      `tool` (0 brush of `radius` mm, 1 smart fill and 2 same-colour fill up to edges of `angle` degrees),
//      leaving `state` (0 erases; a colour's filament slot; 1 enforce, 2 block; 1 fuzzy). `end`: the finger lifted.
//      `flat`: the brush is a disc instead of a ball.
//   op "height": everything from `from` to `to` mm above the plate gets `state`.
//   op "gaps": areas smaller than `area` mm2 take the colour around them; the answer's `gaps` says how many did.
//   `clip` [nx, ny, nz, d], with any of these: the model is cut open, points with n.p > d (its own frame) are away
//      and are neither hit nor painted.
//   op "undo", "redo"; op "clear": everything of `kind` comes off; op "overhangs": faces flatter than `angle` get `state`.
FN(paintApply)(JNIEnv* env, jobject, jstring jop, jfloatArray jrays, jobject jbuf)
{
    try {
        std::lock_guard<std::mutex> lk(g_paint_mutex);
        if (!g_paint) return out(env, err("Nothing is being painted"));
        PaintSession& s = *g_paint;
        const json op = json::parse(jstr(env, jop));
        const std::string what = op.value("op", std::string("show"));
        const int n_state = std::clamp(op.value("state", 0), 0, (int)EnforcerBlockerType::ExtruderMax);
        const EnforcerBlockerType state = EnforcerBlockerType(n_state);
        int gaps = -1;
        if (what == "undo") { if (paint_step_back(s, s.undo, s.redo)) --s.steps; }
        else if (what == "redo") { if (paint_step_back(s, s.redo, s.undo)) ++s.steps; }
        else {
            paint_show(s, op.value("kind", s.kind < 0 ? 0 : s.kind));
            const std::vector<float> clip = op.value("clip", std::vector<float>());
            for (PaintPart& p : s.parts) {
                p.clip = TriangleSelector::ClippingPlane();
                if (clip.size() != 4) continue;
                const Vec3f n(clip[0], clip[1], clip[2]), own = p.place.linear().transpose() * n;
                p.clip = TriangleSelector::ClippingPlane({own.x(), own.y(), own.z(), clip[3] - n.dot(p.place.translation())});
            }
            s.flat = op.value("flat", false);
            if (what == "stroke") {
                std::vector<float> rays;
                if (jrays) {
                    rays.resize((size_t)env->GetArrayLength(jrays));
                    if (!rays.empty()) env->GetFloatArrayRegion(jrays, 0, (jsize)rays.size(), rays.data());
                }
                const int tool = op.value("tool", (int)ptBrush);
                if (tool == ptBrush) paint_brush(s, rays, state, std::clamp(op.value("radius", 2.f), 0.05f, 50.f));
                else paint_fill(s, rays, tool, state, std::clamp(op.value("angle", 30.f), 0.f, 90.f));
                if (op.value("end", false) || tool != ptBrush) paint_close_step(s);
            } else if (what == "clear") {
                for (PaintPart& p : s.parts)
                    if (!annotation(*p.volume, s.kind).empty()) { p.selector->reset(); p.touched = true; }
                paint_close_step(s);
            } else if (what == "overhangs") {
                paint_overhangs(s, state, op.value("angle", 30.f));
                paint_close_step(s);
            } else if (what == "height") {
                paint_height(s, state, op.value("from", 0.f), op.value("to", 0.f));
                paint_close_step(s);
            } else if (what == "gaps") {
                gaps = 0;
                for (PaintPart& p : s.parts) {
                    // a part nothing is painted on is one single area
                    if (annotation(*p.volume, s.kind).empty()) continue;
                    const int n = p.selector->fill_gaps(p.trafo.cast<float>(), std::clamp(op.value("area", 1.), 0.01, 100.));
                    if (n > 0) { gaps += n; p.touched = true; }
                }
                paint_close_step(s);
            }
        }
        json answer = paint_state(env, s, jbuf);
        if (gaps >= 0) answer["gaps"] = gaps;
        return out(env, answer);
    } catch (const std::exception& e) {
        LOGE("paintApply: %s", e.what());
        return out(env, err(e.what()));
    }
}

// Writes what is painted on the model to a paint file (see write_paint). Answer: {colours:[k…] the
// filament slots painted with, supports, enforcers, seam, fuzzy: whether any of that is painted}.
FN(paintSave)(JNIEnv* env, jobject, jstring jpath)
{
    try {
        std::lock_guard<std::mutex> lk(g_paint_mutex);
        if (!g_paint) return out(env, err("Nothing is being painted"));
        PaintSession& s = *g_paint;
        paint_close_step(s);
        const std::string path = jstr(env, jpath);
        if (!write_paint(*s.object, path)) {
            boost::system::error_code ec;
            fs::remove(path, ec);
            return out(env, err("Couldn't save what was painted"));
        }
        std::vector<bool> used((size_t)EnforcerBlockerType::ExtruderMax + 1, false);
        for (const PaintPart& p : s.parts) {
            const FacetsAnnotation& a = p.volume->mmu_segmentation_facets;
            if (a.empty()) continue;
            const std::vector<bool>& states = a.get_data().used_states;
            for (size_t k = 1; k < states.size() && k < used.size(); ++k) if (states[k]) used[k] = true;
        }
        json colours = json::array();
        for (size_t k = 1; k < used.size(); ++k) if (used[k]) colours.push_back(k);
        // supports painted on (not only kept off) somewhere: those need supports switched on to print
        bool enforcers = false;
        for (const PaintPart& p : s.parts) {
            const FacetsAnnotation& a = p.volume->supported_facets;
            enforcers |= !a.empty() && a.get_data().used_states.size() > 1 && a.get_data().used_states[(size_t)EnforcerBlockerType::ENFORCER];
        }
        return out(env, json{{"ok", true}, {"colours", colours}, {"supports", paint_has(s, pkSupport)}, {"enforcers", enforcers},
                             {"seam", paint_has(s, pkSeam)}, {"fuzzy", paint_has(s, pkFuzzy)}});
    } catch (const std::exception& e) {
        LOGE("paintSave: %s", e.what());
        return out(env, err(e.what()));
    }
}

extern "C" JNIEXPORT void JNICALL Java_app_orcamobile_core_OrcaCore_paintClose(JNIEnv*, jobject)
{
    std::lock_guard<std::mutex> lk(g_paint_mutex);
    g_paint.reset();
}

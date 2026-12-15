// JNI bridge between Orca Mobile (Kotlin) and OrcaSlicer's libslic3r.
// Every entry point returns JSON text. Licensed AGPL-3.0 like OrcaSlicer.

#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <cmath>
#include <memory>
#include <mutex>
#include <set>
#include <string>

#include <boost/filesystem.hpp>
#include <boost/log/core.hpp>
#include <boost/log/expressions.hpp>
#include <boost/log/trivial.hpp>
#include <nlohmann/json.hpp>

#include "libslic3r/libslic3r.h"
#include "libslic3r/libslic3r_version.h"
#include "libslic3r/Utils.hpp"
#include "libslic3r/Model.hpp"
#include "libslic3r/Print.hpp"
#include "libslic3r/PrintConfig.hpp"
#include "libslic3r/Preset.hpp"
#include "libslic3r/PresetBundle.hpp"
#include "libslic3r/GCode/GCodeProcessor.hpp"
#include "libslic3r/BoundingBox.hpp"

using json = nlohmann::json;
using namespace Slic3r;
namespace fs = boost::filesystem;

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "OrcaCore", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "OrcaCore", __VA_ARGS__)

namespace {

JavaVM*                       g_vm = nullptr;
std::mutex                    g_mutex;   // serialises bundle access + slicing
std::unique_ptr<PresetBundle> g_bundle;
std::string                   g_vendor;  // vendor currently loaded into g_bundle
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

// Load the Orca filament library plus one vendor. Caches (.opc) are written next to the JSON.
void ensure_vendor(const std::string& vendor)
{
    if (g_bundle && g_vendor == vendor) return;
    auto b = std::make_unique<PresetBundle>();
    b->set_generate_vendor_caches(true);
    std::vector<PresetBundle::VendorSource> vs{{PresetBundle::ORCA_FILAMENT_LIBRARY, g_profiles}};
    if (vendor != PresetBundle::ORCA_FILAMENT_LIBRARY) vs.push_back({vendor, g_profiles});
    std::vector<std::string> failed;
    auto res = b->load_vendors(vs, ForwardCompatibilitySubstitutionRule::EnableSilent, true, nullptr, &failed);
    if (!failed.empty()) throw Slic3r::RuntimeError("Couldn't load profiles for " + vendor + ": " + res.second);
    b->update_system_maps();
    g_bundle = std::move(b);
    g_vendor = vendor;
}

std::string printer_model_of(const Preset& p)
{
    if (auto* o = p.config.option<ConfigOptionString>("printer_model")) return o->value;
    return {};
}

bool listable(const Preset& p) { return p.is_system && p.is_visible && !p.is_default; }

json bed_of(const DynamicPrintConfig& cfg)
{
    BoundingBoxf bb;
    if (auto* area = cfg.option<ConfigOptionPoints>("printable_area"))
        for (const Vec2d& pt : area->values) bb.merge(pt);
    double h = cfg.has("printable_height") ? cfg.opt_float("printable_height") : 250.;
    if (!bb.defined) bb = BoundingBoxf(Vec2d(0, 0), Vec2d(220, 220));
    return json{{"w", bb.size().x()}, {"d", bb.size().y()}, {"h", h}, {"x0", bb.min.x()}, {"y0", bb.min.y()}};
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
        fs::create_directories(dat / "tmp");
        set_temporary_dir((dat / "tmp").string());
        g_profiles = res / "profiles";
        boost::log::core::get()->set_filter(boost::log::trivial::severity >= boost::log::trivial::warning);
        return out(env, json{{"ok", true}, {"version", SLIC3R_VERSION}});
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
        ensure_vendor(vendor);
        json a = json::array();
        auto vit = g_bundle->vendors.find(vendor);
        if (vit == g_bundle->vendors.end()) return out(env, a);
        for (const auto& m : vit->second.models) {
            json nozzles = json::array(), presets = json::array();
            for (const auto& v : m.variants) nozzles.push_back(v.name);
            for (const Preset& p : g_bundle->printers)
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
        if (!g_bundle->printers.select_preset_by_name(name, true))
            return out(env, err("Printer profile not found: " + name));
        g_bundle->update_compatible(PresetSelectCompatibleType::Always);
        const Preset& printer = g_bundle->printers.get_selected_preset();
        json fil = json::array(), proc = json::array();
        for (const Preset& p : g_bundle->filaments) if (listable(p) && p.is_compatible) fil.push_back(p.name);
        for (const Preset& p : g_bundle->prints) if (listable(p) && p.is_compatible) proc.push_back(p.name);
        std::string def_fil, def_proc;
        if (auto* o = printer.config.option<ConfigOptionStrings>("default_filament_profile"); o && !o->values.empty()) def_fil = o->values.front();
        if (auto* o = printer.config.option<ConfigOptionString>("default_print_profile")) def_proc = o->value;
        auto contains = [](const json& a, const std::string& s) { for (auto& x : a) if (x == s) return true; return false; };
        if (!contains(fil, def_fil)) def_fil = fil.empty() ? "" : fil[0].get<std::string>();
        if (!contains(proc, def_proc)) def_proc = proc.empty() ? "" : proc[0].get<std::string>();
        return out(env, json{{"ok", true}, {"bed", bed_of(printer.config)}, {"filaments", fil}, {"processes", proc},
                             {"defaultFilament", def_fil}, {"defaultProcess", def_proc}, {"model", printer_model_of(printer)}});
    } catch (const std::exception& e) {
        return out(env, err(e.what()));
    }
}

FN(presetOptions)(JNIEnv* env, jobject, jstring jtype, jstring jname)
{
    try {
        std::lock_guard<std::mutex> lk(g_mutex);
        if (!g_bundle) return out(env, json::object());
        const Preset* p = collection(jstr(env, jtype)).find_preset(jstr(env, jname), false);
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
                   {"type", type_name(d->type)}, {"sidetext", d->sidetext}, {"mode", (int)d->mode}};
            if (!d->enum_values.empty()) { e["enum_values"] = d->enum_values; e["enum_labels"] = d->enum_labels; }
            if (d->min > -FLT_MAX) e["min"] = d->min;
            if (d->max < FLT_MAX) e["max"] = d->max;
            o[k.get<std::string>()] = e;
        }
    } catch (const std::exception& e) { LOGE("optionDefs: %s", e.what()); }
    return out(env, o);
}

extern "C" JNIEXPORT void JNICALL Java_app_orcamobile_core_OrcaCore_cancel(JNIEnv*, jobject)
{
    if (Print* p = g_print.load()) p->cancel();
}

FN(slice)(JNIEnv* env, jobject, jstring jreq, jobject listener)
{
    std::lock_guard<std::mutex> lk(g_mutex);
    JniProgress progress{env->NewGlobalRef(listener), nullptr};
    progress.method = env->GetMethodID(env->GetObjectClass(listener), "onProgress", "(ILjava/lang/String;)V");
    json result;
    try {
        json req = json::parse(jstr(env, jreq));
        if (!g_bundle) throw Slic3r::RuntimeError("Pick a printer first");
        std::string printer = req["printer"], filament = req["filament"], process = req["process"];
        if (!g_bundle->printers.select_preset_by_name(printer, true)) throw Slic3r::RuntimeError("Unknown printer " + printer);
        g_bundle->update_compatible(PresetSelectCompatibleType::Never);
        if (!g_bundle->prints.select_preset_by_name(process, true)) throw Slic3r::RuntimeError("Unknown process " + process);
        if (!g_bundle->filaments.select_preset_by_name(filament, true)) throw Slic3r::RuntimeError("Unknown filament " + filament);
        g_bundle->filament_presets = {filament};

        // Apply user edits to the edited presets so full_config() picks them up.
        auto apply_ovr = [&](PresetCollection& c, const char* key) {
            if (!req.contains("overrides") || !req["overrides"].contains(key)) return;
            DynamicPrintConfig& cfg = c.get_edited_preset().config;
            for (auto& [k, v] : req["overrides"][key].items()) {
                try {
                    ConfigSubstitutionContext ctx(ForwardCompatibilitySubstitutionRule::Disable);
                    cfg.set_deserialize(k, v.get<std::string>(), ctx);
                } catch (const std::exception& e) { LOGE("override %s: %s", k.c_str(), e.what()); }
            }
        };
        apply_ovr(g_bundle->printers, "printer");
        apply_ovr(g_bundle->prints, "print");
        apply_ovr(g_bundle->filaments, "filament");

        DynamicPrintConfig config = g_bundle->full_config();
        // Also apply filament overrides directly: full_config() rebuilds filament vectors from the filament list.
        if (req.contains("overrides") && req["overrides"].contains("filament"))
            for (auto& [k, v] : req["overrides"]["filament"].items()) {
                try { ConfigSubstitutionContext ctx(ForwardCompatibilitySubstitutionRule::Disable); config.set_deserialize(k, v.get<std::string>(), ctx); } catch (...) {}
            }
        config.option<ConfigOptionInts>("filament_map", true)->values = {1};
        if (!config.has("nozzle_volume_type") || config.option<ConfigOptionEnumsGeneric>("nozzle_volume_type")->values.empty()) {
            auto* nv = config.option<ConfigOptionEnumsGeneric>("nozzle_volume_type", true);
            nv->values.resize(1, nvtStandard);
        }

        progress(1, "Loading models");
        Model model;
        for (auto& o : req["objects"]) {
            Model part = Model::read_from_file(o["path"].get<std::string>(), nullptr, nullptr, LoadStrategy::AddDefaultInstances);
            for (ModelObject* src : part.objects) {
                ModelObject* mo = model.add_object(*src);
                if (o.contains("name")) mo->name = o["name"].get<std::string>();
                mo->center_around_origin(false);
                if (mo->instances.empty()) mo->add_instance();
                ModelInstance* inst = mo->instances.front();
                double s = o.value("scale", 1.0);
                inst->set_scaling_factor(Vec3d(s, s, s));
                inst->set_rotation(Vec3d(0, 0, o.value("rotZ", 0.0) * M_PI / 180.0));
                inst->set_offset(Vec3d(o.value("x", 0.0), o.value("y", 0.0), 0));
                mo->ensure_on_bed();
            }
        }
        if (model.objects.empty()) throw Slic3r::RuntimeError("No printable objects");

        Print print;
        g_print = &print;
        print.is_BBL_printer() = g_vendor == "BBL";
        print.set_plate_origin(Vec3d::Zero());
        print.set_status_callback([&](const PrintBase::SlicingStatus& st) { progress(st.percent, st.text); });
        Model::setExtruderParams(config, 1);
        print.apply(model, config);
        Model::setPrintSpeedTable(config, print.config());

        std::vector<StringObjectException> warnings;
        StringObjectException verr = print.validate(&warnings);
        if (!verr.string.empty()) throw Slic3r::RuntimeError(verr.string);
        if (print.empty()) throw Slic3r::RuntimeError("Nothing to slice: is the model inside the build plate?");

        print.process();
        progress(90, "Generating G-code");
        GCodeProcessorResult gres;
        std::string path = print.export_gcode(req["output"].get<std::string>(), &gres, nullptr);
        g_print = nullptr;

        const PrintStatistics& ps = print.print_statistics();
        json w = json::array();
        for (auto& x : warnings) w.push_back(x.string);
        char grams[32];
        snprintf(grams, sizeof grams, "%.2f", ps.total_weight);
        result = json{{"ok", true}, {"gcode", path}, {"printTime", ps.estimated_normal_print_time}, {"filamentGrams", grams},
                      {"filamentMm", ps.total_used_filament}, {"warnings", w}};
        progress(100, "Done");
    } catch (const CanceledException&) {
        g_print = nullptr;
        result = err("Slicing cancelled");
    } catch (const std::exception& e) {
        g_print = nullptr;
        LOGE("slice: %s", e.what());
        result = err(e.what());
    }
    env->DeleteGlobalRef(progress.listener);
    return out(env, result);
}

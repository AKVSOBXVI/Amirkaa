import SwiftUI
import UniformTypeIdentifiers

@main
struct GhaddAlBasarIOSApp: App {
    @StateObject private var store = GhaddSettingsStore()

    var body: some Scene {
        WindowGroup {
            MainTabView()
                .environmentObject(store)
                .environment(\.layoutDirection, .rightToLeft)
        }
    }
}

@MainActor
public final class GhaddSettingsStore: ObservableObject {
    @Published public var settings = AppSettings()
    @Published public var statusMessage: String?

    public init() {}

    public func toggleLiveApp(id: String, enabled: Bool) {
        if enabled {
            settings.liveStreamPermittedApps.insert(id)
        } else {
            settings.liveStreamPermittedApps.remove(id)
        }
    }
}

struct MainTabView: View {
    var body: some View {
        TabView {
            MediaStudioTabView()
                .tabItem { Label("الوسيط", systemImage: "photo.on.rectangle") }
            ShieldModeTabView()
                .tabItem { Label("الدرع", systemImage: "shield.lefthalf.filled") }
            LiveStreamBlurTabView()
                .tabItem { Label("البث", systemImage: "video.fill") }
            SettingsTabView()
                .tabItem { Label("الإعدادات", systemImage: "gearshape.fill") }
        }
    }
}

struct MediaStudioTabView: View {
    @EnvironmentObject private var store: GhaddSettingsStore

    var body: some View {
        NavigationStack {
            List {
                Section("الوسيط (@media_face_mask — قص الصور وتصدير الفيديو)") {
                    Text("قناع بيضاوي ناعم متدرج الحواف يغطي ملامح الوجه فقط ويتكيّف مع لون البشرة والإضاءة، مع إبقاء الشعر والقبعة واللحية والملابس واضحة خارج القناع.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Picker("اختيار الأشخاص", selection: $store.settings.personFilter) {
                        ForEach(PersonFilter.allCases) { filter in
                            Text(filter.displayNameAr).tag(filter)
                        }
                    }
                    .pickerStyle(.segmented)
                    Text("موحّد في قص الصور والكاميرا/الفيديو (Single-Pass) بتتبع مباشر مستمر بدون حركة عشوائية وتبديل صامت (Double Buffering).")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            .navigationTitle("الوسيط")
        }
    }
}

struct ShieldModeTabView: View {
    @EnvironmentObject private var store: GhaddSettingsStore

    var body: some View {
        NavigationStack {
            List {
                Section("الدرع (@shield_blur_overlay — تمويه كثيف بحواف ناعمة)") {
                    Toggle("إظهار الخطوط والزوايا الخضراء وشارة «قفل ذكي»", isOn: $store.settings.showSmartLockChrome)
                        .accessibilityIdentifier("shield_smart_lock_chrome_toggle")
                    Toggle("تفعيل القفل الذكي المستمر (Hold-Lock)", isOn: $store.settings.smartLockEnabled)
                    Toggle("تمويه بقية الأشخاص أثناء القفل", isOn: $store.settings.smartLockBlurOthers)
                    Picker("نطاق التغطية", selection: $store.settings.blurTarget) {
                        ForEach(BlurTarget.allCases) { target in
                            Text(target.displayNameAr).tag(target)
                        }
                    }
                    Text("مربع/مستطيل ضبابي كثيف جداً بحواف ناعمة يغطي ملامح الشخص بالكامل دون إظهار التفاصيل الواضحة. يتبع الوجه مباشرة بدون حركة عشوائية مع دورة تدقيق 1800ms.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                Section("التجاوز الإجباري") {
                    Label("OVERRIDE_LINGERIE_BODY = 1.0f مفعّل دائماً لتمويه أي امرأة عارية أو بملابس داخلية حتى مع اختيار «الرجال فقط».", systemImage: "exclamationmark.shield.fill")
                        .font(.footnote)
                }
            }
            .navigationTitle("الدرع")
        }
    }
}

struct LiveStreamBlurTabView: View {
    @EnvironmentObject private var store: GhaddSettingsStore

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Label(
                        "قيود البث الرسمية في iOS: تطبيقات TikTok وInstagram الرسمية تمنع استقبال طبقات التمويه الخارجية للمشاهدين. استخدم هذا المسار للمعاينة الداخلية أو مع ReplayKit / أدوات البث المدعومة.",
                        systemImage: "info.circle.fill"
                    )
                    .font(.footnote)
                }

                Section("معاينة البث المباشر") {
                    ZStack(alignment: .topTrailing) {
                        RoundedRectangle(cornerRadius: 20)
                            .fill(Color.secondary.opacity(0.16))
                            .frame(height: 220)
                            .overlay(
                                VStack(spacing: 8) {
                                    Image(systemName: "video.badge.checkmark")
                                        .font(.largeTitle)
                                    Text(store.settings.liveFaceBlurEnabled ? "تمويه الوجه نشط لحظياً" : "بدون تمويه الوجه")
                                        .font(.subheadline.bold())
                                }
                            )

                        // Quick top-right corner pill toggling face blur on/off inside supported preview paths.
                        Button {
                            store.settings.liveFaceBlurEnabled.toggle()
                        } label: {
                            HStack(spacing: 6) {
                                Circle()
                                    .fill(store.settings.liveFaceBlurEnabled ? Color.green : Color.gray)
                                    .frame(width: 8, height: 8)
                                Text(store.settings.liveFaceBlurEnabled ? "تمويه الوجه" : "بدون تمويه")
                                    .font(.caption.bold())
                            }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 8)
                            .background(.ultraThinMaterial, in: Capsule())
                        }
                        .padding(10)
                        .accessibilityIdentifier("live_top_right_blur_toggle")
                    }

                    Picker("نمط العرض", selection: $store.settings.liveRenderMode) {
                        ForEach(BlurRenderMode.allCases) { mode in
                            Text(mode.displayNameAr).tag(mode)
                        }
                    }
                    .pickerStyle(.segmented)
                }

                Section("تفعيل لكل تطبيق (Per-App Toggle)") {
                    ForEach(LiveStreamAppOption.catalog) { option in
                        Toggle(
                            option.labelAr,
                            isOn: Binding(
                                get: { store.settings.liveStreamPermittedApps.contains(option.id) },
                                set: { store.toggleLiveApp(id: option.id, enabled: $0) }
                            )
                        )
                    }
                }
            }
            .navigationTitle("البث المباشر")
        }
    }
}

struct SettingsTabView: View {
    @EnvironmentObject private var store: GhaddSettingsStore
    @State private var showExporter = false
    @State private var showImporter = false

    var body: some View {
        NavigationStack {
            List {
                Section("المدققان المستقلان للملامح") {
                    VStack(alignment: .leading) {
                        Text("عتبة مدقق المرأة: \(String(format: "%.2f", store.settings.femaleAuditThreshold))")
                        Slider(value: $store.settings.femaleAuditThreshold, in: 0.35...0.75)
                    }
                    VStack(alignment: .leading) {
                        Text("عتبة مدقق الرجل: \(String(format: "%.2f", store.settings.maleAuditThreshold))")
                        Slider(value: $store.settings.maleAuditThreshold, in: 0.35...0.75)
                    }
                    Text("يعمل كل مدقق بوزن وعتبة مستقلة مع فحص اللحية والشوارب، وبقاء OVERRIDE_LINGERIE_BODY = 1.0f كأولوية قصوى.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Section("حفظ واستعادة الإعدادات (JSON محلي)") {
                    Button {
                        showExporter = true
                    } label: {
                        Label("تصدير ملف الإعدادات (JSON)", systemImage: "square.and.arrow.up")
                    }
                    Button {
                        showImporter = true
                    } label: {
                        Label("استيراد ملف الإعدادات (JSON)", systemImage: "square.and.arrow.down")
                    }
                    if let msg = store.statusMessage {
                        Text(msg).font(.footnote).foregroundStyle(.green)
                    }
                }

                Section("الإصدار") {
                    Text("غضّ البصر iOS — v\(GhaddAppMeta.versionName) (Build \(GhaddAppMeta.buildNumber))")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
            .navigationTitle("الإعدادات")
            .fileExporter(
                isPresented: $showExporter,
                document: GhaddProfileJSONDocument(profile: GhaddSettingsProfile(settings: store.settings)),
                contentType: .json,
                defaultFilename: "ghadd_al_basar_ios_profile.json"
            ) { result in
                switch result {
                case .success:
                    store.statusMessage = "تم تصدير ملف الإعدادات بنجاح"
                case .failure(let error):
                    store.statusMessage = "تعذر التصدير: \(error.localizedDescription)"
                }
            }
            .fileImporter(
                isPresented: $showImporter,
                allowedContentTypes: [.json]
            ) { result in
                switch result {
                case .success(let url):
                    let accessed = url.startAccessingSecurityScopedResource()
                    defer { if accessed { url.stopAccessingSecurityScopedResource() } }
                    do {
                        let data = try Data(contentsOf: url)
                        let decoded = try SettingsBackupManager.decode(data)
                        store.settings = decoded.settings
                        store.statusMessage = "تم استيراد الإعدادات بنجاح (\(decoded.settings.liveStreamPermittedApps.count) تطبيق بث)"
                    } catch {
                        store.statusMessage = "تعذر الاستيراد: \(error.localizedDescription)"
                    }
                case .failure(let error):
                    store.statusMessage = "تم إلغاء الاستيراد: \(error.localizedDescription)"
                }
            }
        }
    }
}

import SwiftUI
import PhotosUI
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

/// Persists `AppSettings` locally in `UserDefaults` so switching blur modes (`الوسيط` / `الدرع`)
/// and toggling Smart Lock chrome survive app restarts without resetting any active masks.
@MainActor
public final class GhaddSettingsStore: ObservableObject {
    private static let defaultsKey = "ghadd_al_basar_ios_settings_v1"

    @Published public var settings: AppSettings {
        didSet { saveSettings() }
    }
    @Published public var statusMessage: String?

    /// Shared processors whose render modes update **in place** without clearing tracked masks.
    public let videoProcessor = SinglePassVideoProcessor()
    public let imageProcessor = MediaImageProcessor()

    public init() {
        if let raw = UserDefaults.standard.data(forKey: Self.defaultsKey),
           let decoded = try? JSONDecoder().decode(AppSettings.self, from: raw) {
            self.settings = decoded
        } else {
            self.settings = AppSettings()
        }
        videoProcessor.updateRenderConfigInPlace(from: self.settings)
    }

    public func selectBlurRenderMode(_ mode: BlurRenderMode) {
        guard settings.liveRenderMode != mode else { return }
        settings.liveRenderMode = mode
        // Update active pipeline in place so no tracked face/body mask is dropped or reset mid-switch.
        videoProcessor.updateRenderConfigInPlace(from: settings)
    }

    public func applyImportedSettings(_ imported: AppSettings) {
        settings = imported
        videoProcessor.updateRenderConfigInPlace(from: imported)
    }

    public func toggleLiveApp(id: String, enabled: Bool) {
        if enabled {
            settings.liveStreamPermittedApps.insert(id)
        } else {
            settings.liveStreamPermittedApps.remove(id)
        }
    }

    private func saveSettings() {
        if let encoded = try? JSONEncoder().encode(settings) {
            UserDefaults.standard.set(encoded, forKey: Self.defaultsKey)
        }
        videoProcessor.updateRenderConfigInPlace(from: settings)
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

enum MediaCropPreset: String, CaseIterable, Identifiable {
    case full = "FULL"
    case square = "SQUARE_1_1"
    case portrait = "PORTRAIT_4_5"
    case landscape = "LANDSCAPE_16_9"

    var id: String { rawValue }

    var labelAr: String {
        switch self {
        case .full: return "كامل"
        case .square: return "1:1"
        case .portrait: return "4:5"
        case .landscape: return "16:9"
        }
    }

    func normalizedRect(for size: CGSize) -> CGRect? {
        guard self != .full, size.width > 0, size.height > 0 else { return nil }
        let targetAspect: CGFloat
        switch self {
        case .full: return nil
        case .square: targetAspect = 1.0
        case .portrait: targetAspect = 4.0 / 5.0
        case .landscape: targetAspect = 16.0 / 9.0
        }
        let currentAspect = size.width / size.height
        if currentAspect > targetAspect {
            let w = targetAspect / currentAspect
            return CGRect(x: (1.0 - w) * 0.5, y: 0, width: w, height: 1.0)
        } else {
            let h = currentAspect / targetAspect
            return CGRect(x: 0, y: (1.0 - h) * 0.5, width: 1.0, height: h)
        }
    }
}

struct MediaStudioTabView: View {
    @EnvironmentObject private var store: GhaddSettingsStore
    @State private var selectedItem: PhotosPickerItem?
    @State private var originalImage: UIImage?
    @State private var processedImage: UIImage?
    @State private var cropPreset: MediaCropPreset = .full
    @State private var sessionFeedback: String?

    var body: some View {
        NavigationStack {
            List {
                Section("الوسيط (@media_face_mask — قص الصور ومعالجة الفيديو)") {
                    Text("قناع بيضاوي ناعم متدرج الحواف يغطي ملامح الوجه ويتناغم مع لون البشرة والإضاءة المحيطة بكثافة تمويه عالية داخل القناع، مع إبقاء الشعر والقبعة/الطاقية واللحية والملابس واضحة خارج القناع دون حواف مربعة حادة.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Picker("اختيار الأشخاص", selection: $store.settings.personFilter) {
                        ForEach(PersonFilter.allCases) { filter in
                            Text(filter.displayNameAr).tag(filter)
                        }
                    }
                    .pickerStyle(.segmented)
                    .onChange(of: store.settings.personFilter) { _ in reprocessIfLoaded() }

                    PhotosPicker(selection: $selectedItem, matching: .images) {
                        Label(
                            originalImage == nil ? "اختيار صورة للقص والمعالجة" : "اختيار صورة جديدة",
                            systemImage: "photo.badge.plus"
                        )
                    }
                    .accessibilityIdentifier("media_pick_photo_button")
                    .onChange(of: selectedItem) { item in
                        guard let item else { return }
                        Task {
                            if let data = try? await item.loadTransferable(type: Data.self),
                               let uiImg = UIImage(data: data) {
                                await MainActor.run {
                                    originalImage = uiImg
                                    cropPreset = .full
                                    sessionFeedback = nil
                                    reprocessIfLoaded()
                                }
                            }
                        }
                    }
                }

                if originalImage != nil || processedImage != nil {
                    Section("القص والنتيجة الحالية") {
                        Picker("نسبة القص", selection: $cropPreset) {
                            ForEach(MediaCropPreset.allCases) { preset in
                                Text(preset.labelAr).tag(preset)
                            }
                        }
                        .pickerStyle(.segmented)
                        .accessibilityIdentifier("media_crop_preset_picker")
                        .onChange(of: cropPreset) { _ in reprocessIfLoaded() }

                        if let preview = processedImage ?? originalImage {
                            Image(uiImage: preview)
                                .resizable()
                                .scaledToFit()
                                .frame(maxWidth: .infinity, maxHeight: 300)
                                .clipShape(RoundedRectangle(cornerRadius: 16))
                                .accessibilityIdentifier("media_cropped_preview_image")
                        }

                        if let processedImage {
                            HStack(spacing: 12) {
                                Button {
                                    UIImageWriteToSavedPhotosAlbum(processedImage, nil, nil, nil)
                                    sessionFeedback = "تم حفظ الصورة المعالجة في الألبوم بنجاح"
                                } label: {
                                    Label("حفظ الصورة", systemImage: "square.and.arrow.down")
                                        .frame(maxWidth: .infinity)
                                }
                                .buttonStyle(.borderedProminent)
                                .accessibilityIdentifier("media_save_cropped_photo_button")

                                Button(role: .destructive) {
                                    discardCurrentImageAndReset()
                                } label: {
                                    Label("تجاهل الصورة", systemImage: "trash")
                                        .frame(maxWidth: .infinity)
                                }
                                .buttonStyle(.bordered)
                                .accessibilityIdentifier("media_discard_photo_button")
                            }
                        }

                        if let sessionFeedback {
                            Text(sessionFeedback)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .navigationTitle("الوسيط")
            .onChange(of: store.settings.liveRenderMode) { _ in reprocessIfLoaded() }
            .onChange(of: store.settings.blurTarget) { _ in reprocessIfLoaded() }
            .onChange(of: store.settings.blurIntensity) { _ in reprocessIfLoaded() }
            .onChange(of: store.settings.showSmartLockChrome) { _ in reprocessIfLoaded() }
        }
    }

    private func reprocessIfLoaded() {
        guard let img = originalImage else { return }
        let normRect = cropPreset.normalizedRect(for: img.size)
        processedImage = store.imageProcessor.processImage(
            img,
            normalizedCropRect: normRect,
            settings: store.settings,
            renderMode: store.settings.liveRenderMode
        )
    }

    /// Clears the current cropped result, resets session state, and returns immediately ready for a new photo.
    private func discardCurrentImageAndReset() {
        selectedItem = nil
        originalImage = nil
        processedImage = nil
        cropPreset = .full
        sessionFeedback = nil
        store.videoProcessor.clearAllActiveBlurState()
    }
}

struct ShieldModeTabView: View {
    @EnvironmentObject private var store: GhaddSettingsStore

    var body: some View {
        NavigationStack {
            List {
                Section("الدرع (@shield_blur_overlay — الضبابية الكاملة الكثيفة)") {
                    Toggle("إظهار الخطوط والزوايا الخضراء وشارة «قفل ذكي»", isOn: $store.settings.showSmartLockChrome)
                        .accessibilityIdentifier("shield_smart_lock_chrome_toggle")
                    Toggle("تفعيل القفل الذكي المستمر (Hold-Lock)", isOn: $store.settings.smartLockEnabled)
                    Toggle("تمويه بقية الأشخاص أثناء القفل", isOn: $store.settings.smartLockBlurOthers)
                    Picker("نطاق التغطية", selection: $store.settings.blurTarget) {
                        ForEach(BlurTarget.shieldScopeCases) { target in
                            Text(target.displayNameAr).tag(target)
                        }
                    }
                    .pickerStyle(.segmented)
                    .accessibilityIdentifier("shield_scope_picker")

                    VStack(alignment: .leading, spacing: 4) {
                        Text("شدة التمويه: \(Int((store.settings.blurIntensity * 100).rounded()))%")
                            .font(.subheadline)
                        Slider(value: $store.settings.blurIntensity, in: 0.25...1.0, step: 0.05)
                            .accessibilityIdentifier("shield_blur_intensity_slider")
                    }

                    Text(
                        store.settings.blurTarget.isFullBodyTarget
                        ? "نطاق «الجسم كاملاً»: يغطي الجسم من أعلى الرأس حتى أسفل الجسم بتمويه كثيف جداً بزوايا دائرية وحواف ناعمة يمنع وضوح التفاصيل."
                        : "نطاق «الوجه بالكامل»: يغطي كامل منطقة الرأس والوجه (الجبهة، العينين، الأنف، الفم، الفك، الأذنين، والشعر) مع هامش أمان يمنع تسرّب أي ملامح."
                    )
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    Text("تتبع فوري عند أول ظهور (Zero-Delay First Frame) مع فصل طبقة الرسم عن التدقيق (1800ms) ومنع التقطيع عبر Hold-Lock وDouble Buffering وتطبيق قاعدة العكس الصريح للرجل.")
                        .font(.caption)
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

                    Picker(
                        "نمط العرض",
                        selection: Binding(
                            get: { store.settings.liveRenderMode },
                            set: { store.selectBlurRenderMode($0) }
                        )
                    ) {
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
                Section("اختيار نمط التمويه") {
                    Picker(
                        "نمط التمويه",
                        selection: Binding(
                            get: { store.settings.liveRenderMode },
                            set: { store.selectBlurRenderMode($0) }
                        )
                    ) {
                        Text("الوسيط (قناع عضوي بلون البشرة)").tag(BlurRenderMode.mediatorContour)
                        Text("الدرع (ضبابية كاملة كثيفة)").tag(BlurRenderMode.shieldBox)
                    }
                    .pickerStyle(.inline)
                    .accessibilityIdentifier("settings_blur_render_mode_picker")

                    if store.settings.liveRenderMode == .shieldBox {
                        Picker("نطاق الدرع", selection: $store.settings.blurTarget) {
                            ForEach(BlurTarget.shieldScopeCases) { target in
                                Text(target.displayNameAr).tag(target)
                            }
                        }
                        .pickerStyle(.segmented)
                        .accessibilityIdentifier("settings_shield_scope_picker")

                        VStack(alignment: .leading, spacing: 4) {
                            Text("شدة التمويه: \(Int((store.settings.blurIntensity * 100).rounded()))%")
                                .font(.subheadline)
                            Slider(value: $store.settings.blurIntensity, in: 0.25...1.0, step: 0.05)
                                .accessibilityIdentifier("settings_shield_blur_intensity_slider")
                        }

                        Toggle("إظهار الخطوط والزوايا الخضراء وشارة «قفل ذكي»", isOn: $store.settings.showSmartLockChrome)
                            .accessibilityIdentifier("settings_smart_lock_chrome_toggle")
                    }

                    Text(
                        store.settings.liveRenderMode == .mediatorContour
                        ? "الوسيط: قناع بيضاوي ناعم متدرج الحواف يغطي ملامح الوجه فقط ويتكيّف مع لون البشرة والإضاءة المحيطة، مع إبقاء الشعر والقبعة/الطاقية واللحية والملابس واضحة خارج القناع."
                        : "الدرع: مربع/مستطيل ضبابي بزوايا دائرية وحواف متدرجة ناعمة يغطي الوجه بالكامل (مع الأذنين والشعر) أو الجسم كاملاً، مع منزلق شدة التمويه وخيار إظهار/إخفاء القفل الذكي."
                    )
                    .font(.footnote)
                    .foregroundStyle(.secondary)

                    Text("يُحفظ الاختيار محلياً ويُصدّر/يُستورد ضمن ملف JSON، ويتم التبديل مباشرة دون إعادة ضبط القناع النشط.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                Section("المدققان المستقلان للملامح") {
                    VStack(alignment: .leading) {
                        Text("عتبة مدقق المرأة: \(String(format: "%.2f", store.settings.femaleAuditThreshold))")
                        Slider(value: $store.settings.femaleAuditThreshold, in: 0.35...0.75)
                    }
                    VStack(alignment: .leading) {
                        Text("عتبة مدقق الرجل: \(String(format: "%.2f", store.settings.maleAuditThreshold))")
                        Slider(value: $store.settings.maleAuditThreshold, in: 0.35...0.75)
                    }
                    Text("تُفحص ملامح الرجل أولاً (اللحية/الشارب، حدة الفك، سماكة الحاجب)، وأي وجه لا يحملها يُصنّف تلقائياً كـ «امرأة»، مع بقاء OVERRIDE_LINGERIE_BODY = 1.0f كأولوية قصوى.")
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
                        store.applyImportedSettings(decoded.settings)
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

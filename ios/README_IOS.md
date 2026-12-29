# غضّ البصر — نسخة iOS (Swift / SwiftUI)

هذا المجلد (`ios/`) منفصل تماماً عن مشروع Android (Kotlin / Gradle في `app/`).

## الإصدار
- `versionName`: **1.14**
- `buildNumber`: **15**
- `bundleIdentifier`: `com.aistudio.ghaddalbasar.khfpzm.ios`

## البنية
- `GhaddAlBasar/Models/ProtectionModels.swift`: النماذج الموحدة وإعدادات الدرع والوسيط والبث.
- `GhaddAlBasar/AI/IndependentGenderAuditors.swift`: مدققان مستقلان للمرأة والرجل مع فحص اللحية/الشوارب وتجاوز `OVERRIDE_LINGERIE_BODY = 1.0`.
- `GhaddAlBasar/AI/TrackingAndHoldLock.swift`: تصحيح قلب إحداثيات Vision، مصفوفة التحويل الأفينية (`roll/yaw/scale/position`)، التمويه الفوري من الإطار الأول (`FirstFrameFastPathController`)، `Hold-Lock`، وجدولة التدقيق الخلفي (`1800ms`).
- `GhaddAlBasar/Rendering/BlurRenderer.swift`: قناع الوسيط العضوي (عينة لون البشرة بالوسيط) منفصلاً عن مربع/مستطيل الدرع وشارة «قفل ذكي».
- `GhaddAlBasar/Media/SinglePassVideoProcessor.swift`: معالجة وتصدير فيديو بمرور واحد عبر `AVAssetReader` + `AVAssetWriter` + `Vision`.
- `GhaddAlBasar/Data/SettingsBackupManager.swift`: تصدير واستيراد ملف الإعدادات المحلي (`JSON`).
- `GhaddAlBasar/Views/GhaddAlBasarViews.swift`: واجهات SwiftUI شاملة مفاتيح تفعيل البث لكل تطبيق وزر التبديل السريع في الزاوية العلوية اليمنى وتنبيه قيود البث الرسمية في iOS.

## التشغيل والبناء
افتح مجلد `ios/GhaddAlBasar` داخل **Xcode 15+ على جهاز macOS** وأضف الملفات إلى هدف تطبيق SwiftUI (iOS 16+) مع تفعيل صلاحية الكاميرا `NSCameraUsageDescription` ومكتبة الصور `NSPhotoLibraryUsageDescription` و`NSPhotoLibraryAddUsageDescription`.

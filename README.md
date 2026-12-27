# تطبيق غضّ البصر (Ghadd Al-Basar)

تطبيق Android أصلي (Kotlin + Jetpack Compose) للتمويه البصري المحلي وحماية الخصوصية على الجهاز.

## تنزيل ملف APK المباشر لهواتف Android

بعد رفع المشروع إلى الفرع `main` (أو `master`) واكتمال سير العمل التلقائي في **GitHub Actions**، يصبح ملف APK جاهزاً للتنزيل المباشر بصيغة `.apk` بدون ملف مضغوط ZIP:

- **رابط التنزيل المباشر لأحدث إصدار (GitHub
- • رابط التنزيل المباشر لملف APK:

https://github.com/AKVSOBXVI/Amirkaa/releases/download/debug-latest/app-debug.apk


- **صفحة الإصدار (Latest Debug APK):**  
  https://github.com/AKVSOBXVI/Amirka/releases/tag/debug-latest
- **مرفقات البناء (Actions Artifacts):**  
  من تبويب **Actions** ← آخر تشغيل لسير العمل **Android Debug APK Build** ← `ghadd-albasar-debug-apk`.

> يتم تجهيز ملف APK خارج التطبيق فقط (دون إضافة أي أزرار أو إعدادات تثبيت داخل واجهة التطبيق).

### خطوات التثبيت على هاتف Android
1. نزّل ملف `app-debug.apk` على الهاتف من رابط الإصدار أعلاه.
2. افتح الملف من مدير الملفات أو إشعارات المتصفح.
3. إذا طلب النظام ذلك، اسمح بتثبيت التطبيقات غير المعروفة للمتصفح أو مدير الملفات ثم أكمل التثبيت.

## بناء ملف APK محلياً

يتوافق المشروع مع Gradle Wrapper المضمّن (`gradle-9.3.1`) وJDK 17 وAndroid SDK 36 (`minSdk = 24`):

```bash
./gradlew :app:assembleDebug
```

ناتج البناء الجاهز للتثبيت:
- `app/build/outputs/apk/debug/app-debug.apk`

## البناء والنشر التلقائي عبر GitHub Actions

يُدار البناء التلقائي عبر ملف `.github/workflows/android-build.yml` والذي يقوم عند كل دفع إلى `main`/`master` أو تشغيل يدوي بما يلي:
1. استعادة `debug.keystore` من `debug.keystore.base64` (لثبات توقيع التحديثات على الهاتف).
2. بناء الحزمة عبر `./gradlew :app:assembleDebug --no-daemon --stacktrace`.
3. التحقق من وجود ملف APK وصحة توقيعه.
4. رفع الملف كـ Artifact باسم `ghadd-albasar-debug-apk` ونشر ملف `app-debug.apk` مباشرة في GitHub Releases تحت الوسم `debug-latest` باسم **Latest Debug APK** مع استبدال المرفقات القديمة تلقائياً.

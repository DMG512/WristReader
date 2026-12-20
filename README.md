# WristReader — читалка PDF и DOCX для Wear OS

Небольшое приложение для чтения документов прямо на часах Wear OS. Интерфейс рассчитан на круглый экран и локальную работу: приложение не запрашивает доступ к интернету и не отправляет документы на сервер.

## Возможности

- Выбор PDF и DOCX через системный диалог файлов Android (OpenDocument).
- Запоминание последнего открытого документа и кнопка «Продолжить».
- Отображение PDF по одной странице с прокруткой длинных страниц и переходом назад/вперёд.
- Извлечение абзацев из DOCX с прокруткой и регулировкой размера шрифта.
- Ограничение размера растровой страницы PDF, чтобы снизить риск нехватки памяти на часах.

## Ограничения первой версии

- PDF отображается как изображение страницы: поиск, выделение и копирование текста пока не реализованы.
- Зашифрованные паролем PDF не поддерживаются системным PdfRenderer.
- DOCX преобразуется в обычный текст. Форматирование, изображения, колонтитулы, списки с сохранением стиля и точная геометрия таблиц не сохраняются.
- Поддерживается .docx, но не старый бинарный формат .doc.
- Системный выбор файлов показывает только доступные на конкретных часах локальные и облачные провайдеры. На части часов понадобится сначала перенести документ в доступное хранилище.
- Приложение не включает телефон-компаньон для передачи документов на часы.

## Технологии и версии

- Kotlin 2.5.0 и Compose Compiler Gradle Plugin 2.5.0.
- Android Gradle Plugin 9.4.1, Gradle 9.6.0, JDK 17.
- Android SDK: compileSdk 37.2, targetSdk 36, minSdk 30.
- Compose BOM 2026.09.00, Wear Compose Material 3 1.7.2.
- Android PdfRenderer для PDF; ZipInputStream и XmlPullParser для извлечения текста DOCX.

Версии Gradle и зависимостей зафиксированы, чтобы сборка была воспроизводимой. SHA-256 дистрибутива Gradle задаётся в gradle/wrapper/gradle-wrapper.properties; небольшой bootstrap-класс скачивает Gradle 9.6.0 и проверяет его контрольную сумму перед запуском. Для bootstrap нужен JDK 17.

## Сборка

Требуется Android Studio с поддержкой Android Gradle Plugin 9.4.x, JDK 17 и установленной Android SDK Platform 37.2. При первой сборке Gradle и зависимости загружаются из официальных репозиториев.

1. Открой папку проекта WristReader в Android Studio.
2. Дождись Gradle Sync.
3. Выбери Wear OS emulator или подключённые часы и нажми Run.

Из командной строки из корня проекта:

```bash
./gradlew assembleDebug
```

В Windows:

```bat
gradlew.bat assembleDebug
```

APK после успешной сборки будет находиться в app/build/outputs/apk/debug/app-debug.apk.

## GitHub Actions

Workflow .github/workflows/android.yml автоматически собирает debug APK после push в основную или feature-ветку и после pull request в main. Успешная сборка публикует артефакт wristreader-debug-apk на 14 дней во вкладке Actions соответствующего запуска workflow.

## Публикация релиза

После слияния в `main` workflow `.github/workflows/release.yml` собирает устанавливаемый debug APK, создаёт тег `v1.0.0` и публикует GitHub Release с APK и SHA-256 контрольной суммой. Подробности находятся в `RELEASE_NOTES.md`.

## Установка на часы через ADB

Включи Developer options и Wireless debugging на часах, подключи ADB и выполни:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Для установки через GitHub Actions сначала скачай артефакт wristreader-debug-apk, распакуй его и установи получившийся app-debug.apk.

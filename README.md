# NoScreenTime

> Считает время, которое экран телефона провёл выключенным.

Не «сколько ты сидишь в телефоне», а наоборот — сколько экран отдыхал. Цифры обновляются сами раз в 30 секунд и переживают чистку статистики Android.

## 📸 Screenshot

![NoScreenTime](screenshots/noscreentime.jpg)

## Что делает

- **Считает время с выключенным экраном** — через `UsageStats` (`SCREEN_INTERACTIVE` / `SCREEN_NON_INTERACTIVE`).
- **Свой журнал** — `files/journal.json` в формате `{"yyyy-MM-dd": ms}`. Чистка системной статистики его не трогает.
- **Merge по максимуму** — при восстановлении берётся большее значение, ничего не теряется.
- **«ВСЕГО ЗА ВСЁ ВРЕМЯ»** — сумма всего времени + месяц (30 × 24 ч) «в подарок».
- **Бэкап в Download** — `journal.json` через MediaStore, не чаще раза в 30 минут + `SyncWorker` раз в 6 часов.
- **Восстановление** — через `ACTION_OPEN_DOCUMENT`, выбрать `NoScreenTime-journal.json`.
- **Экспорт в TXT** — те же цифры, что на экране, в `Download/NoScreenTime`. Каждый экспорт — новый файл.

## Скачать

**[NoScreenTime 2.1 →](https://github.com/Zimberkik/NoScreenTime/releases/latest)**

Файл: `NoScreenTime-2.1.apk` (debug-подпись, keystore нет).

## Установка

1. Установить APK (разрешить неизвестные источники).
2. Открыть приложение и дать **доступ к Usage Access** (Настройки → Специальный доступ → Доступ к данным об использовании).
3. По желанию отключить оптимизацию батареи — иначе `SyncWorker` может реже запускаться.

## Сборка

```powershell
.\gradlew.bat assembleDebug
```

APK появится в `app\build\outputs\apk\debug\app-debug.apk`.

## Структура

| Путь | Что это |
|---|---|
| `app\src\main\java\...\MainActivity.java` | интерфейс, цифры, экспорт TXT |
| `app\src\main\java\...\TimeCore.java` | подсчёт, журнал, merge, импорт |
| `app\src\main\java\...\SyncWorker.java` | периодический бэкап |
| `app\src\main\java\...\BootReceiver.java` | старт после перезагрузки |
| `bin\NoScreenTime-2.1.apk` | готовый APK |

## Лицензия

MIT — делай что хочешь, только сохрани копирайт. См. [LICENSE](LICENSE).

---

Часть коллекции **ZimSoft** → [все проекты](https://github.com/Zimberkik)

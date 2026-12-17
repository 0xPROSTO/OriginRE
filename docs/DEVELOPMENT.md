# Разработка

## Сборка

- JDK 21 (на более новых `jlink` падает в `:libxposed-api:compileReleaseJavaWithJavac`).
- Android SDK с платформой `android-37.0`: путь в `local.properties` (`sdk.dir=…`) или в `ANDROID_HOME`.
- Gradle 9.5.0 из wrapper: AGP 8.13.2 не работает с Gradle 9.6 и новее.

```
./gradlew :app:assembleRelease
```

APK подписывается отладочным ключом из SDK. Код не сжимается и не переименовывается: хуки находят классы модуля по именам.

## Как устроен модуль

- Точка входа — `zrx.zeroxware.core.OriginOs7Entry` (`META-INF/xposed/java_init.list`, API libxposed 101).
- `HookRouter` решает, какие хуки ставить в каком процессе: `system_server`, SystemUI, плагин SystemUI vivo, рабочий стол, Настройки, плеер Origin, Google.
- Пакеты, которые модуль просит у Vector, перечислены в `META-INF/xposed/scope.list` и `ScopeTargets`. Чужие пакеты модуль не хукает, исключение — полоса клавиатур для глобуса.
- Каждая функция ставится отдельно: если на прошивке нет нужного класса или метода, пропускается только она, а в диагностике остаётся запись.
- Обфусцированные имена рабочего стола меняются от прошивки к прошивке. Они собраны по поколениям в `LauncherNames`.
- Библиотеки libxposed лежат в `vendor/`, откуда они взяты — в `vendor/provenance.json`.

Код разложен по пакетам областей в `app/src/main/java/zrx/zeroxware/`: `glass`, `launcher`, `icons`, `island`, `notificationcenter` и другие. Список функций по разделам приложения — в [MODULES.md](MODULES.md).

## Диагностика

- Тег logcat — `ZeroXWare`.
- Полный журнал каждого процесса пишется в `files/zeroxware-diagnostics/hooks-<pid>.log` внутри данных процесса (до 2 МиБ на файл). Сводку по всем процессам показывает само приложение: «Состояние хуков» в разделе «Модуль».
- Стадии записей: `CLASS_FOUND`, `CLASS_MISSING`, `METHOD_FOUND`, `METHOD_MISSING`, `REGISTERED`, `CALLBACK`, `CALLBACK_ERROR`, `VALUE_CHANGED`, `APPLIED`, `NOT_APPLIED`. `VALUE_CHANGED` значит только, что хук изменил значение: виден ли результат на экране, надо смотреть глазами.
- После трёх ошибок обработчик хука отключается до перезапуска процесса. Содержимое уведомлений и аргументы хуков в журнал не попадают.

Любую функцию можно выключить аварийно, даже если интерфейс приложения недоступен:

```
adb shell settings put global zeroxware_disable_<Функция> 1
```

`<Функция>` — имя класса, например `ShakeToFall`. Действует после перезапуска процесса; вернуть — `settings delete global zeroxware_disable_<Функция>`.

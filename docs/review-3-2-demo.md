# Задание 3-2 · проверка и демонстрация варианта 1

Проверена рабочая копия `test` поверх `2546512` (та же ревизия, что у `task3-1-2`). Изменения 3-2 на момент проверки локальные. Ссылки ведут к строкам этой версии. Код приложения и тесты в ходе ревью не менялись.

**Вердикт — частичное соответствие.** Реализованы общие механизмы и основные виды сценариев из [§ 2](../task_3-2.md#L145). В [§ 4](../task_3-2.md#L179) допускается набор тестов. Проблема в том, что часть исходных данных и действий в этом наборе пропущена или подменена. Кроме того, в двух случаях движок расходится с собственным журналом или с проверяемым допуском.

> **Статус после доработки.** Все четыре пункта ниже исправлены, ссылки в тексте
> описывают проверенную ревизию и оставлены как история ревью. Атомарность шага и
> условие на предполагаемом снимке реализованы в `ProcessEngine.stage(...)`/
> `Staged.applyTo(...)` и проверяются регрессиями `ExtensionTests`; пять строк
> прогоняются подряд в `JournalReplayTests`. Что именно изменилось — в
> [TASK_3-2_EXPLANATION.md](../TASK_3-2_EXPLANATION.md) и
> [docs/variant-medtech-tor.md](variant-medtech-tor.md).

## Что исправить до защиты

1. **Отказ может изменить объект без записи в `changes`.** Через API после начала ТО ИВЛ-4012 отправил `adjust_device` с упорядоченным `values={"volume_deviation":12.4,"serial":"bad"}`. Получил `rejected` из-за защищённого номера. GET объектов показал 12,4 вместо 4,2. [write](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L192) записывает каждое поле сразу, а [step](../src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L66) получает список изменений только при успешном возврате. [Тест отказа](../src/test/java/ru/spbsetu/moipis/process/ExtensionTests.java#L158) передаёт единственное неверное поле. Нужен тест с двумя полями и проверкой объекта и лога. Сначала следует подготовить все изменения и проверить получателей событий, затем применить изменения вместе с переходом.
2. **Калибровка проверяет старый замер.** Передал ДК-11 команду `calibrate` с `accuracy=4.8` при исходных 1,2. Получил `accepted`, состояние `serviceable` и изменение 1,2 → 4,8 при [допуске 3](../examples/medtech-tor.yaml#L42). [Условие](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L150) вычисляется до [записи](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L163). Отдельная приёмка аппарата ещё проверит датчик. Для подтверждающего перехода стоит проверять предполагаемый снимок с новыми замерами либо запретить совмещение записи и подтверждения. Возможность отдельно записать дефект нужно сохранить.
3. **Сверить пять строк с оригиналом** по таблице ниже. В частности, дать Титову возможность подписывать работы как инженеру в июле и ноябре. Сейчас [у него только роль метролога](../examples/medtech-tor.yaml#L107), а [подпись требует engineer](../examples/medtech-tor.yaml#L186).
4. **Перед показом через браузер исправить выбор объектов.** [Фильтр](../src/main/resources/static/process-app.js#L293) требует точного совпадения класса. У ИВЛ шаблон родительский, поэтому в списке остаются шесть узлов. [Поиск по предкам](../src/main/resources/static/process-app.js#L29) выполняется уже после выбора. Его стоит переиспользовать при фильтрации. После команды [обновляются только процессы](../src/main/resources/static/process-app.js#L250), значения объектов загружаются [при открытии](../src/main/resources/static/process-app.js#L285). Форма [отправляет values без metadata](../src/main/resources/static/process-app.js#L257). GUI по [условию](../task_3-2.md#L155) необязателен. Для демонстрации ниже используется API.

## Сверка с бумажным журналом

| [Строка бланка](../tor_samples/01_medtech_gost_58451.md#L23) | Что фактически проверяют тесты |
|---|---|
| 12.02 · ИВЛ-4012 | [Плановый цикл](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L83), дата, вид ТО, две подписи и два события есть. Расходник и текст решения в этом тесте не переданы. Ниже они добавлены в запросы. |
| 04.05 · ИВЛ-5108 | [Тест АКБ](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L202) проверяет отказ при 58%, замену на 96% и приёмку. Дата, вид работ и расходник в тесте отсутствуют. |
| 19.07 · ИВЛ-4087 | В [паспорте объекта](../examples/medtech-tor.yaml#L73) отклонение объёма 6,4% вместо 5,1%. 6,4% относится к ДК-18. [Тест](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L138) верно меняет датчик на 1,1%, но работы подписывает Громов вместо Титова. |
| 14.09 · ИВЛ-4012 | [Заявка](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L248), [отказ при 12,4%](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L223) и [исправление 10,5 → 3,8](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L257) проверяются отдельно. Нет повторного цикла 12,4 → 3,8 с ДК-11 4,8 → 1,4 и БП-04 88%. Для записи дефекта датчика без замены ячейки стоит предусмотреть отдельное действие измерения. |
| 03.11 · ИВЛ-5108 | [Документация](variant-medtech-tor.md#L166) ссылается на [два цикла ИВЛ-4012](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L280). Нет повторного обслуживания ИВЛ-5108 после мая с 7,0%, 1,5%, 91% и подписями Титова и Карпова. |

[Паспортные графы](../tor_samples/01_medtech_gost_58451.md#L15) ищите в [параметрах класса](../examples/medtech-tor.yaml#L10) и [значениях экземпляров](../examples/medtech-tor.yaml#L50). Для второй таблицы идентификатор объекта связывает команду с паспортом. Дата, вид ТО, описание, расходники и решение могут идти в `metadata`, замеры — в `values` и `changes`, ФИО и должность определяются по [user](../examples/medtech-tor.yaml#L104). Подписи моделируются выполнением двух переходов. Сервис [не требует](../src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L124) заполнения граф. Начальные значения и неизменившиеся замеры автоматически в `changes` не попадают.

## Демонстрация по шагам

### 1. Запуск и создание модели

В первом PowerShell из корня проекта запустите свежий экземпляр. Для повторного показа остановите его через Ctrl+C и запустите снова. Путь аудита уникален для каждого прогона.

```powershell
$env:MOPS_MODEL = 'classpath:medtech-tor.yaml'
$env:MOPS_AUDIT = 'logs/demo-' + [guid]::NewGuid().ToString() + '.jsonl'
$env:MOPS_AUDIT
.\gradlew.bat bootRun --args="--server.address=127.0.0.1 --server.port=39743"
```

[Настройки](../src/main/resources/application.properties#L2) выбирают YAML и файл аудита. [Spring](../src/main/java/ru/spbsetu/moipis/config/ProcessConfiguration.java#L23) через Jackson читает YAML в [Model.Configuration](../src/main/java/ru/spbsetu/moipis/model/Model.java#L16), создаёт каталог, движок, журнал и сервис. Это **внедрение зависимостей**. В тесте [вместо файла передают log::add](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L38) через тот же интерфейс аудита.

[Catalog](../src/main/java/ru/spbsetu/moipis/model/Catalog.java#L34) собирает параметры классов, [загружает объекты](../src/main/java/ru/spbsetu/moipis/model/Catalog.java#L116) и [строит обратные связи](../src/main/java/ru/spbsetu/moipis/model/Catalog.java#L166). В YAML аппарат указывает датчик и АКБ. Из `reverse: owner` узел узнаёт аппарат, а `unique` ограничивает повторное владение. Количество узлов проверяется при приёмке. [Шаблон](../src/main/java/ru/spbsetu/moipis/model/Catalog.java#L79) ищется сначала у самого класса, затем у предка с `inherit: true`. Поэтому [два подкласса](../examples/medtech-tor.yaml#L24) используют один процесс с разными пределами 10 и 15%.

Покажите три разных сущности. [Template](../src/main/java/ru/spbsetu/moipis/model/Model.java#L80) описывает правила для всех аппаратов. [ObjectState](../src/main/java/ru/spbsetu/moipis/model/ObjectState.java#L17) хранит паспорт, живые значения и связи конкретного аппарата, а [snapshot](../src/main/java/ru/spbsetu/moipis/model/ObjectState.java#L46) даёт копию для чтения. [Instance](../src/main/java/ru/spbsetu/moipis/model/Model.java#L162) хранит текущее состояние процесса и последнее действие. Загрузка девяти объектов сама по себе процессы не запускает.

### 2. Февраль. Плановое ТО и две подписи

Во втором PowerShell выполняйте блок построчно после появления сообщения о запуске. Функция выводит результат самой команды. События смотрите в файле.

```powershell
$api = 'http://127.0.0.1:39743/api/processes'
function Send-MopsStep($user, $object, $action, $values = @{}, $metadata = @{}) {
    $cmd = [ordered]@{type='action'; user=$user; object=$object}
    if ($action -eq 'start') { $cmd.type = 'start' } else { $cmd.action = $action }
    if ($values.Count) { $cmd.values = $values }
    if ($metadata.Count) { $cmd.metadata = $metadata }
    $body = [Text.Encoding]::UTF8.GetBytes(($cmd | ConvertTo-Json -Depth 6))
    $r = Invoke-RestMethod "$api/commands" -Method Post -ContentType 'application/json' -Body $body
    "$object $action -> $($r.result) $($r.state_after) $($r.reason)"
}
Send-MopsStep gromov vent-4012 start
Send-MopsStep titov sensor-dk11 start
Send-MopsStep titov battery-bp04 start
Send-MopsStep gromov vent-4012 begin_maintenance @{} @{date='12.02.2026'; work='ТО-1'}
Invoke-RestMethod $api | ForEach-Object { $_ } | Format-Table object,state,last_action
Send-MopsStep titov sensor-dk11 calibrate
Send-MopsStep titov battery-bp04 confirm_charge
Send-MopsStep gromov vent-4012 works_completed @{} @{parts='Фильтр бактериальный — 1 шт.'}
Send-MopsStep lebedeva vent-4012 accept @{} @{decision='Допущен к эксплуатации'}
```

| Действие | Что объяснить и открыть в IDE |
|---|---|
| Три `start` | [Контроллер](../src/main/java/ru/spbsetu/moipis/api/ProcessController.java#L29) передаёт JSON в [сервис](../src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L31). [Разбор](../src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L88) создаёт [Start или Action](../src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L161). Это **Command**. [start](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L96) проверяет отсутствие второго запуска и роль, находит начальное состояние, кладёт экземпляр в карту. Аппарат в `operating`, оба узла в `serviceable`. |
| Громов начинает ТО | [Переход YAML](../examples/medtech-tor.yaml#L150) ведёт в `maintenance`. [transition](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L141) отбирает переход по состоянию и триггеру, проверяет условия, однозначность и роль. Роль перехода приоритетнее роли состояния. Поэтому [заявку на ремонт](../examples/medtech-tor.yaml#L157) из того же состояния вправе подать Лебедева. |
| Запрашиваем состояния | [emit](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L166) создаёт два адресных события. [Сервис](../src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L44) последовательно опустошает FIFO-очередь. [deliver](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L124) сверяет отправителя со связью `owner`. [ДК-11](../examples/medtech-tor.yaml#L244) переходит в `calibration`, [БП-04](../examples/medtech-tor.yaml#L283) в `charging`. В журнале одна команда и два события с её UUID в `parent_id`. |
| Титов подтверждает узлы | [calibrate](../examples/medtech-tor.yaml#L256) проверяет 1,2 ≤ 3, [confirm_charge](../examples/medtech-tor.yaml#L292) проверяет 92 ≥ 80. Оба узла возвращаются в `serviceable`. [Движок](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L174) сохраняет последнее действие. Событие [сохраняет прежний last_action](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L134). |
| Громов подписывает работы | [works_completed](../examples/medtech-tor.yaml#L186) переводит аппарат в `inspection`. Этот переход допускается и с непроверенными узлами. Контроль стоит на следующем шаге. |
| Лебедева принимает | [accept](../examples/medtech-tor.yaml#L208) требует паспортные поля, допуск аппарата, состав, состояния, последние действия и замеры узлов. [Conditions](../src/main/java/ru/spbsetu/moipis/process/Conditions.java#L51) реализует **Interpreter** для языка условий. Внутри группы действует И, между группами ИЛИ. Для АКБ допустимы замена или подтверждение заряда. [Границы](../src/main/java/ru/spbsetu/moipis/process/Conditions.java#L146) берутся из фактического класса. Итог — `operating`. Для нового цикла повторяют начало ТО без повторного `start`. |

Это **табличный конечный автомат**. Состояния описаны данными, отдельных классов поведения для каждого состояния по паттерну State здесь нет. Доставка событий синхронная, адресаты вычисляются по связям. [Агрегаты](../src/main/java/ru/spbsetu/moipis/process/Conditions.java#L36) выбираются по имени как функции-стратегии. Команды, интерпретатор и очередь существовали в 3-1-2. Новыми стали наследование шаблона, работа с изменяемыми замерами, `set`, права записи и переходов, обратные связи, несколько источников события и расширенный аудит.

**Дополнительная проверка** — в свежем февральском цикле вместо `calibrate` выполнить `visual_check`. [Тест возврата](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L120) показывает, почему исправного состояния мало. После отказа Лебедева выполняет [return_for_rework](../examples/medtech-tor.yaml#L199), оба узла проходят проверку снова, затем повторяются обе подписи.

### 3. Май. Узел инициирует ремонт

В том же втором окне выполните следующий блок.

```powershell
Send-MopsStep gromov vent-5108 start
Send-MopsStep titov sensor-dk25 start
Send-MopsStep titov battery-bp19 start
Send-MopsStep titov battery-bp19 report_fault @{} @{date='04.05.2026'; work='Контроль технического состояния'}
Send-MopsStep titov battery-bp19 take_for_charge
Send-MopsStep titov battery-bp19 confirm_charge
Send-MopsStep titov battery-bp19 replace_module @{} @{parts='БП-19 — 1 шт.'}
Send-MopsStep titov sensor-dk25 calibrate
Send-MopsStep gromov vent-5108 works_completed
Send-MopsStep karpov vent-5108 accept
```

1. [БП-19](../examples/medtech-tor.yaml#L97) стартует с ёмкостью 58%. Само значение не генерирует событие. Титов вызывает [report_fault](../examples/medtech-tor.yaml#L279), блок переходит в `fault` и отправляет `node_fault` владельцу.
2. [ИВЛ-5108](../examples/medtech-tor.yaml#L164) принимает событие от любого из двух типов узлов и рассылает `maintenance_started`. ДК-25 начинает калибровку. В реальном JSONL есть дополнительный **отказ доставки** для БП-19. Блок уже в `fault`, а обработчик предусмотрен только из `serviceable`. Команда остаётся успешной. Блок переводится в `charging` вручную через [take_for_charge](../examples/medtech-tor.yaml#L291).
3. При 58% подтверждение отклоняется, состояние остаётся `charging`. [replace_module](../examples/medtech-tor.yaml#L298) задаёт `set: {capacity: 96}`. [write](../src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L182) объединяет `set` и `values`, проверяет права для пользовательских значений, тип и `writable`. При совпадении ключей побеждает `values`. В логе появляется `{"parameter":"capacity","before":58,"after":96}`. Это учебное значение из YAML.
4. После калибровки и двух подписей аппарат снова в эксплуатации. Для сравнения откройте [июльский тест](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L138). Там новое значение 1,1 передаёт пользователь через `values` при [replace_cell](../examples/medtech-tor.yaml#L255), а калибровка идёт отдельным шагом.

### 4. Чтение журнала и запуск тестов

Из корня проекта во втором окне выберите созданный файл. Если запущены другие демонстрации, укажите путь из первого окна явно.

```powershell
$file = Get-ChildItem logs/demo-*.jsonl | Sort-Object LastWriteTime -Descending | Select-Object -First 1
$rows = Get-Content $file.FullName -Encoding UTF8 | ForEach-Object { ConvertFrom-Json $_ }
$rows | Format-Table kind,object,state_before,state_after,result,reason
$rows | Where-Object { $_.changes -or $_.metadata } | ConvertTo-Json -Depth 8
.\gradlew.bat test --rerun-tasks
```

[step](../src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L60) формирует [Result](../src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L145) для каждого шага. [JsonLines](../src/main/java/ru/spbsetu/moipis/process/AuditLog.java#L34) сохраняет по одному JSON на строку. У события собственный UUID и ссылка на непосредственную причину. Метаданные остаются у команды. В двух показанных циклах до диагностических проб получилось 23 строки — 18 команд и 5 событий. Два отказа описаны выше.

Проверено через `gradlew.bat test --rerun-tasks --offline` на Java 27. Прошли 37 прежних тестов, 14 [тестов расширений](../src/test/java/ru/spbsetu/moipis/process/ExtensionTests.java#L84) и 13 [тестов медтехники](../src/test/java/ru/spbsetu/moipis/process/MedTechJournalTests.java#L25), всего 64 без пропусков. Собран `bootJar`. HTTP-проверка выполнена на этом JAR с отдельным файлом аудита. Для [отчёта](../task_3-2.md#L185) дополнительно нужны обоснование альтернатив, схема изменённых классов, результаты и фрагменты лога. [Предметные схемы](variant-medtech-tor.md#L79) уже есть. Отдельного итогового отчёта 3-2 в проверенной папке не обнаружено.

После доработки набор вырос до 78 тестов без пропусков: `ExtensionTests` — 20,
`MedTechJournalTests` — 14, новый `JournalReplayTests` — 7 сквозных и регрессионных
проверок. Ручной прогон всех пяти строк через API даёт 69 строк JSONL (55 команд и
14 доставок), один ожидаемый отказ и 10 изменений замеров по порядку журнала.

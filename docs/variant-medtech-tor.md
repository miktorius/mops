# Вариант 1. Журнал ТО медицинских изделий (ГОСТ Р 58451-2019, приложение Б)

Источник: [tor_samples/01_medtech_gost_58451.md](../tor_samples/01_medtech_gost_58451.md).
Модель: [examples/medtech-tor.yaml](../examples/medtech-tor.yaml).
Пояснения по коду: [TASK_3-2_EXPLANATION.md](../TASK_3-2_EXPLANATION.md).

## Границы модели

Объект процесса — **медицинское изделие** (аппарат ИВЛ), а не строка журнала.
Раздел 1 бланка (перечень изделий) становится паспортом объекта, Раздел 2
(сведения о работах) — повторяющимися циклами процесса и записями JSONL-лога.
Датчик кислорода и блок резервного питания — самостоятельные объекты со своими
процессами, потому что по бланку у них свои контролируемые замеры и своя подпись
специалиста по калибровке.

## Соответствие граф журнала модели

| Графа бланка | Куда ложится |
|---|---|
| Раздел 1: наименование, модель, изготовитель, год, заводской № | Параметры `title`, `model`, `manufacturer`, `year`, `serial` классов аппарата |
| Раздел 1: место размещения | Параметр `location`, значение по умолчанию в базовом классе |
| Дата | `metadata.date` команд цикла (у всех шагов строки одинаковая дата) |
| Наименование, тип, марка, заводской № МИ | Идентификатор объекта в записи лога (`object`) и паспортные параметры |
| Вид ТО (ТО-1, ТО-2, внеплановое) | `metadata.work`; отличие планового от внепланового — разные переходы и роли в `operating` |
| Перечень выполненных работ: отклонение объёма | Параметр `volume_deviation` с допуском подкласса; изменение — поле `changes` |
| Перечень работ: погрешность датчика | Параметр `accuracy` объекта `oxygen_sensor`; `changes` при калибровке/замене |
| Перечень работ: остаточная ёмкость АКБ | Параметр `capacity` объекта `battery`; `changes` при заряде/замене |
| Запасные части, расходные материалы | `metadata.parts` («Фильтр бактериальный — 1 шт.», «Не менялись»); складской учёт не ведётся |
| Решение о дальнейшей эксплуатации | `metadata.decision` команды `accept`/`return_for_rework` плюс сам переход (`inspection → operating` или `inspection → maintenance`) |
| Работы выполнил: должность, Ф.И.О. | Поле `user` команды `works_completed` и `metadata.performer`; роль `engineer`/`metrologist` |
| Работы принял: должность, Ф.И.О. | Поле `user` команды `accept` и `metadata.accepted_by`; роль `inspector` |

Замечаний и отметок об устранении отдельными графами в этом бланке нет — они
выражены описанием работ и решением о допуске. Поэтому текст замечания идёт
в `metadata.remark` перехода возврата, а устранение — в `changes` следующего шага.

## Классы и узлы

```mermaid
classDiagram
    direction LR
    class Ventilator["Аппарат ИВЛ"] {
        title, model, manufacturer, year, serial, location
        volume_deviation: decimal (writable)
        sensors: oxygen_sensor (1, unique)
        batteries: battery (1, unique)
    }
    class Stationary["Стационарный реанимационный"] {
        volume_deviation: допуск <= 10 %
    }
    class Portable["Портативный (транспортный)"] {
        volume_deviation: допуск <= 15 %
    }
    class Sensor["Датчик кислорода"] {
        serial
        accuracy: decimal (writable, <= 3,0 %)
    }
    class Battery["Блок резервного питания"] {
        serial
        capacity: decimal (writable, >= 80 %)
    }
    Stationary --|> Ventilator
    Portable --|> Ventilator
    Ventilator "1" *-- "1" Sensor : sensors
    Ventilator "1" *-- "1" Battery : batteries
```

Композиция строгая: `unique: true` запрещает одному датчику стоять на двух
аппаратах, `reverse: owner` даёт узлу связь с владельцем для событий.

## Участники

| Роль | Пользователь | Полномочия |
|---|---|---|
| `engineer` — инженер по медтехнике | `gromov`, `titov` | Запуск изделия, плановое ТО, запись замеров, подпись исполнителя |
| `metrologist` — специалист по калибровке | `titov` | Запуск узлов, калибровка датчика, контроль ёмкости АКБ, замена узлов |
| `inspector` — принимающий работы | `lebedeva`, `sokolova`, `karpov` | Заявка на внеплановый ремонт, приёмка, возврат на доработку |

Титов в бланке — сервисный инженер, поэтому у него обе технические роли: в июле и
ноябре он сам подписывает работы, а до этого калибрует узлы. Громов — только инженер
по медтехнике (февраль, май, сентябрь), приёмку выполняют заведующие отделениями и
старший фельдшер СМП.

## Схема обмена событиями

```mermaid
flowchart TD
    V["Аппарат ИВЛ: эксплуатация и ТОиР"]
    S["Датчик: эксплуатация и калибровка"]
    B["Блок питания: зарядка и контроль"]

    V -->|maintenance_started, return_for_recheck| S
    V -->|maintenance_started, return_for_recheck| B
    S -->|node_fault| V
    B -->|node_fault| V
```

## Процессы

### Аппарат ИВЛ

```mermaid
stateDiagram-v2
    state "В эксплуатации" as operating
    state "ТО и устранение дефектов" as maintenance
    state "Проверка и приёмка" as inspection
    [*] --> operating
    operating --> maintenance : begin_maintenance (инженер, метролог) / maintenance_started узлам
    operating --> maintenance : request_repair (принимающий) / maintenance_started узлам
    operating --> maintenance : событие node_fault / maintenance_started узлам
    maintenance --> maintenance : adjust_device (инженер, метролог, запись замера)
    maintenance --> maintenance : событие node_fault
    maintenance --> inspection : works_completed (инженер, метролог)
    inspection --> inspection : adjust_device (инженер, метролог)
    inspection --> maintenance : return_for_rework (принимающий) / return_for_recheck узлам
    inspection --> maintenance : событие node_fault
    inspection --> operating : accept (принимающий) [условие приёмки]
```

Условие приёмки: паспорт заполнен, `volume_deviation` в допуске подкласса, состав
узлов в допустимом количестве, каждый узел в состоянии «исправен», его последнее
действие — `calibrate` (датчик) или `confirm_charge`/`replace_module` (АКБ),
и замер узла в допуске. Это ДНФ из двух групп: одна для подтверждённой зарядки,
вторая — для замены модуля.

Условие считается по снимку объекта с теми замерами, которые записывает эта же
команда. Поэтому `accept` с `values` вне допуска отклоняется, а не «проскакивает» по
старому значению. Записать дефектный замер всё равно можно — отдельным
`adjust_device`/`record_measurement` без условия: так в журнал попадает
«выявлено 12,4 %».

### Датчик кислорода

```mermaid
stateDiagram-v2
    state "Исправен" as serviceable
    state "Неисправен" as fault
    state "Калибровка" as calibration
    [*] --> serviceable
    serviceable --> fault : report_fault / node_fault владельцу
    calibration --> fault : report_fault / node_fault владельцу
    serviceable --> calibration : событие maintenance_started или return_for_recheck
    fault --> fault : событие maintenance_started или return_for_recheck
    calibration --> calibration : событие maintenance_started или return_for_recheck
    serviceable --> serviceable : record_measurement (запись accuracy)
    calibration --> calibration : record_measurement (запись accuracy)
    fault --> calibration : take_for_calibration
    calibration --> calibration : replace_cell (запись accuracy)
    calibration --> serviceable : calibrate [accuracy в допуске]
    calibration --> serviceable : visual_check
```

Разные действия ведут в «исправен» не случайно: `visual_check` годится для обхода,
но приёмка требует именно `calibrate` — проверяется `last_action`, а не только
состояние. Обработчики `maintenance_started` и `return_for_recheck` есть в каждом
рабочем состоянии: событие владельца принимается, даже если узел уже неисправен или
уже проверяется. Дефект при этом не теряется, а остаётся на текущем шаге до
`take_for_calibration`.

### Блок резервного питания

```mermaid
stateDiagram-v2
    state "Исправен" as serviceable
    state "Неисправен" as fault
    state "Зарядка и контроль" as charging
    [*] --> serviceable
    serviceable --> fault : report_fault / node_fault владельцу
    charging --> fault : report_fault / node_fault владельцу
    serviceable --> charging : событие maintenance_started или return_for_recheck
    fault --> fault : событие maintenance_started или return_for_recheck
    charging --> charging : событие maintenance_started или return_for_recheck
    charging --> charging : record_measurement (запись capacity)
    fault --> charging : take_for_charge
    charging --> serviceable : confirm_charge [capacity в допуске]
    charging --> serviceable : replace_module (set capacity 96)
```

## Пять строк журнала как сценарии

| Строка | Маршрут | Тест |
|---|---|---|
| 12.02.2026, ИВЛ-4012, ТО-1, без дефектов (4,2 % / 1,2 % / 92 %) | `begin_maintenance` → узлы → `works_completed` → `accept` | `JournalReplayTests.allFiveRowsAreReplayedInChronologicalOrderIntoOneJsonlFile` (шаг `february`), `MedTechJournalTests.februaryRowOfTheJournalUnfoldsIntoOnePlannedCycle` |
| 04.05.2026, ИВЛ-5108, контроль состояния, дефект АКБ (8,5 % / 1,8 % / 58 → 96 %) | `begin_maintenance` → `record_measurement 58` → `report_fault` → `take_for_charge` → `replace_module` → `accept` | `JournalReplayTests` (шаг `may`), `MedTechJournalTests.batteryDefectIsEliminatedByReplacingTheModule` |
| 19.07.2026, ИВЛ-4087, ТО-2, дефект датчика (5,1 % / 6,4 → 1,1 % / 89 %) | `begin_maintenance` от Титова → `record_measurement 6.4` → `report_fault` → `take_for_calibration` → `replace_cell 1.1` → `calibrate` → `accept` | `JournalReplayTests` (шаг `july`), `MedTechJournalTests.julyRowRecordsASensorFaultAndItsElimination` |
| 14.09.2026, ИВЛ-4012, внеплановое ТО (12,4 → 3,8 % / 4,8 → 1,4 % / 88 %) | `request_repair` (принимающий) → `adjust_device 12.4` → `works_completed` → `accept` **отклонён** → `return_for_rework` → `replace_cell 1.4` → `calibrate` → `adjust_device 3.8` → `confirm_charge` → `accept` | `JournalReplayTests` (шаг `september`), `JournalReplayTests.aLaterCycleWithABadMeasurementNeedsTheDefectToBeEliminated` |
| 03.11.2026, ИВЛ-5108, повторное ТО-1 (7,0 % / 1,5 % / 91 %) | тот же маршрут, что 12.02, но на ИВЛ-5108 и с подписью Титова | `JournalReplayTests` (шаг `november`), `JournalReplayTests.allFiveRowsAreReplayedInChronologicalOrderIntoOneJsonlFile` |

`february`, `may`, `july`, `september` и `november` — приватные шаги одного
сквозного теста `JournalReplayTests.allFiveRowsAreReplayedInChronologicalOrderIntoOneJsonlFile`,
который проходит все пять строк подряд на одном экземпляре движка и пишет настоящий
JSONL через `AuditLog.JsonLines`. Он проверяет:

- три изделия обслуживаются повторно, поэтому `inspection → operating` встречается
  у `vent-4012` дважды и у `vent-5108` дважды, а у `vent-4087` — один раз;
- даты строк идут в хронологическом порядке и лежат только в `metadata`;
- `changes` содержит ровно `capacity:58->96`, `accuracy:6.4->1.1`,
  `volume_deviation:4.2->12.4`, `accuracy:1.2->4.8`, `accuracy:4.8->1.4`,
  `volume_deviation:12.4->3.8`, `capacity:92->88`, `volume_deviation:8.5->7`,
  `accuracy:1.8->1.5`, `capacity:96->91` — неизменившиеся замеры в лог не попадают;
- единственные отказы — сентябрьская приёмка, калибровки с заведомо негодным
  замером и попытки подтвердить дефектную ёмкость; доставки событий не отклоняются
  и всегда имеют `parent_id`.

Отрицательные проверки: `acceptanceRequiresEveryNodeToBeServiceableAndCalibrated`,
`visualCheckAloneIsNotEnoughForAcceptance`,
`offToleranceMeasurementIsRecordedAndThenBlocksAcceptance`,
`acceptanceNeedsPassportDataAndAFullComposition`,
`aNodeMayOnlyBeStartedByTheMetrologist`,
`theConfirmationOfANodeIsJudgedByTheValueItWrites`,
`twoSignaturesAreNeededAndTheInspectorCannotSignTheWork`,
`criticalMeasurementsStayInTheJournalEvenWhenTheyAreRejected`,
`aDefectReportedWhileTheOwnerIsAlreadyInMaintenanceDoesNotLoseItsEvent`,
`aDefectReportedFromTheCalibrationStateStillReachesTheOwner`.

## Допущения учебного исполнения

- Срок службы, наработка и график ППР не моделируются: даты — метаданные команд.
- Замена расходников фиксируется текстом в `metadata.parts` и изменением замера;
  номера партий и склад не ведутся.
- Один аппарат имеет ровно один датчик и один блок питания; состав в бланке
  учебного примера именно такой.
- Замена аккумуляторного модуля нормализует ёмкость декларативно
  (`set: {capacity: 96}`), потому что новый модуль по условию задачи исправен.
  Замена ячейки датчика, наоборот, требует передать новый замер в `values`: в бланке
  погрешность после замены (1,1 % и 1,4 %) — это результат последующей калибровки,
  а не свойство запчасти.
- Метролог запускает узлы и выполняет калибровку, но изделие и его плановое ТО
  начинает инженер; заявку на внеплановый ремонт подаёт только принимающий.
- Границы `min`/`max` — это допуск, а не ограничение записи. Поэтому дефектный замер
  попадает в журнал и в `changes`, а отказ возникает на подтверждающем переходе.

# Задание 3-2: что изменилось в коде и как в нём разобраться

Документ объясняет, как версия 3-1-2 превратилась в версию 3-2: какие ограничения
старого движка проявились на журнале ТО медицинских изделий, какие механизмы ядра их
закрыли, какие паттерны проектирования появились и где именно каждый из них виден
в исходниках. Все ссылки — на конкретные файлы и сущности.

- Образец журнала: [tor_samples/01_medtech_gost_58451.md](tor_samples/01_medtech_gost_58451.md)
- Модель варианта: [examples/medtech-tor.yaml](examples/medtech-tor.yaml)
- Описание предметной области: [docs/variant-medtech-tor.md](docs/variant-medtech-tor.md)
- Контракт конфигурации: [docs/configuration.md](docs/configuration.md)

---

## 1. Что было в 3-1-2 и во что упёрлись

Версия 3-1-2 умела: классы с наследованием параметров, объекты, составность через
`type: <класс>`, шаблон на точный класс, ДНФ-условия, роли по состоянию, события
между процессами, JSONL-аудит. Этот каркас полностью сохранён: `ProcessTests`
и `InteractionTests` проходят без изменений в конфигурациях.

Перенос журнала ТО выявил пять ограничений.

| Ограничение 3-1-2 | Что требовал журнал |
|---|---|
| Шаблон привязан к одному точному классу (`Catalog.template` искал только прямое совпадение, `loadTemplates` запрещал второй шаблон) | Один шаблон эксплуатации на базовый класс «аппарат ИВЛ», разные допуски у стационарного и портативного подвидов |
| Значения объекта неизменяемы: команда меняет только состояние процесса | Технические замеры (отклонение объёма, погрешность датчика, ёмкость АКБ) меняются по ходу ремонта, и в журнале нужна запись «было → стало» |
| Роли только у состояния | В состоянии «В эксплуатации» плановое ТО начинает инженер, а заявку на внеплановый ремонт подаёт принимающий |
| Составность — произвольная ссылка: один объект мог входить в несколько владельцев | Узлы аппарата — строгая композиция: клапан/датчик физически стоит на одном изделии, и сбой узла должен «дотянуться» до владельца событием |
| Лог хранит только команду, пользователя и состояния | Графы бланка (дата, вид ТО, замечания, дата пуска) надо складывать в лог, не заводя их полями объекта |

Альтернативы, которые рассмотрели и отбросили:

- **Отдельный класс «запись журнала»** и объект на каждую строку бланка. Отброшено:
  это дублирует процесс и превращает журнал в ersatz-СУБД, а задание требует модель
  сути процессов, а не перенос граф.
- **Копия шаблона для каждого подвида.** Отброшено: нарушает требование общего
  шаблона процесса для подвидов и порождает расхождения при правках.
- **Хардкод обновления замеров в обработчике переходов** («если параметр называется
  так — записать такое»). Отброшено: в коде ядра не должно быть названий из журнала.
- **`set` прямо в `emit`/обработчике события вместо перехода.** Оставили `set`
  у перехода: изменение замера — часть того же шага, что и смена состояния, и
  откат шага автоматически откатывает замер.

---

## 2. Новые механизмы ядра

### 2.1 Наследование шаблонов процесса

Флаг `inherit: true` в описании шаблона и поиск вверх по цепочке классов.

- Конфигурация: `processes[].inherit` в [Model.java](src/main/java/ru/spbsetu/moipis/model/Model.java)
  (`Template.inherit`).
- Поиск: `Catalog.template(String classId)` —
  [Catalog.java:79](src/main/java/ru/spbsetu/moipis/model/Catalog.java#L79). Сначала
  точное совпадение, затем ближайший предок; если у найденного шаблона нет `inherit`,
  подкласс шаблона не получает.
- Модель: `ventilator_service` объявлен на `ventilator` с `inherit: true`,
  подклассы `stationary_ventilator` и `portable_ventilator` своих шаблонов не имеют.
- Допуски при этом разные, потому что `in_range` читает описание параметра
  **фактического** класса объекта: `Conditions.evaluateParameter` →
  `catalog.parameters(object.classId())`
  ([Conditions.java:147](src/main/java/ru/spbsetu/moipis/process/Conditions.java#L147)).
  Отсюда 10 % для стационарного и 15 % для портативного при одном шаблоне.

Проверки: `ExtensionTests.subclassInheritsTheBaseTemplateAndUsesItsOwnTolerance`,
`ExtensionTests.aTemplateWithTheSameClassStillWinsOverInheritance`,
`MedTechJournalTests.portableToleranceIsWiderThanTheStationaryOne`.

### 2.2 Изменяемые технические замеры

Три уровня: объявление, запись, аудит.

1. **Объявление.** Параметр с `writable: true`
   (`Model.Parameter.writable`, [Model.java](src/main/java/ru/spbsetu/moipis/model/Model.java)).
   Изменяемыми могут быть только скалярные параметры.
2. **Запись.** `ProcessEngine.stage(...)` —
   [ProcessEngine.java:229](src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L229).
   Два источника значений: поле `values` команды (нужна роль из `update_roles`) и
   блок `set` перехода. Оба проходят одну проверку `coerce(...)`
   ([ProcessEngine.java:263](src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L263)):
   тип и целочисленность. `min`/`max` намеренно **не** ограничивают запись — это
   допуск, который проверяет предикат `in_range`; поэтому дефектный замер можно
   зафиксировать, а отказ возникнет на приёмке.
3. **Аудит.** `ProcessEngine.Change(parameter, before, after)` —
   [ProcessEngine.java:54](src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L54)
   — попадает в `Outcome.changes()` и далее в поле `changes` записи JSONL
   (`ProcessService.Result.changes`,
   [ProcessService.java:156](src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L156)).

В модели это `volume_deviation`, `accuracy`, `capacity`; в сценарии — `accuracy:
6.4 → 1.1` при замене ячейки и `capacity: 58 → 96` при замене модуля АКБ.

Шаг атомарен: движок сначала **подготавливает** все записи (`stage`), проверяет
типы и роли, вычисляет условие перехода на снимке с новыми значениями
(`ObjectState.snapshot(overrides)`) и адресатов каждого `emit`, и только затем
**применяет** замеры вместе со сменой состояния (`Staged.applyTo`). Если шаг
отклонён (`Rejected`), не меняется ни объект, ни `changes` — это проверяют
`ExtensionTests.aRejectedStepRollsBackEveryFieldOfAnOrderedCommand`,
`ExtensionTests.aRejectedStepKeepsTheRecipientPositionWhenAnEmissionTargetIsMissing`
и `ExtensionTests.measurementsRequireWritableDeclarationAndTheUpdateRole`.
Роль `update_roles` требуется для обоих источников значений: и для `values`, и для
`set` (`ExtensionTests.declarativeSetAlsoRequiresTheUpdateRoleFromTheUser`).
Доставка события выполняется без пользователя, поэтому `set` в обработчике — это
системная реакция узла (`ExtensionTests.aSystemReactionAppliesSetWithoutAUserRole`).

### 2.3 Роли перехода

`Model.Transition.roles` + `ProcessEngine`:

```java
authorize(user, list(candidate.roles()).isEmpty() ? currentState.roles() : candidate.roles());
```

— [ProcessEngine.java:164](src/main/java/ru/spbsetu/moipis/process/ProcessEngine.java#L164).
Проверка выполняется для каждого перехода-кандидата до вычисления его условия, иначе
переход с более узкими ролями маскировал бы отказ «не та роль» сообщением о ложном
условии. Пустой `roles` означает «как раньше»: действуют роли состояния. Заданный —
заменяет их только для этого перехода.

В модели состояние `operating` разрешено ролям `[engineer, metrologist, inspector]`,
но `begin_maintenance` ограничен `[engineer, metrologist]`, а `request_repair` —
`[inspector]`. Так одна и та же пара состояний описывает и плановое ТО, и
внеплановую заявку.

Проверки: `ExtensionTests.oneStateCanExposeDifferentRolesThroughDifferentTransitions`,
`ExtensionTests.transitionRolesOverrideStateRolesOnlyForThatTransitionAndFallBackOtherwise`,
`MedTechJournalTests.plannedAndUnplannedWorkAreDifferentRolesInTheSameState`.

### 2.4 Строгая композиция и обратные связи

Три поля параметра состава (`Model.Parameter`): `unique` и `reverse`.

- Загрузка: `Catalog.generateReverseLinks()` —
  [Catalog.java:166](src/main/java/ru/spbsetu/moipis/model/Catalog.java#L166).
  `unique: true` ведёт реестр «тип члена → владелец» и падает при втором владельце.
  `reverse: <имя>` дописывает члену связь с владельцем.
- Проверка ссылок вынесена в `Catalog.validateLinks()`
  ([Catalog.java:149](src/main/java/ru/spbsetu/moipis/model/Catalog.java#L149)).
- `ObjectState.members(name)`
  ([ObjectState.java:91](src/main/java/ru/spbsetu/moipis/model/ObjectState.java#L91))
  объединяет два источника адресатов: `links` и параметр состава с тем же именем.
  Поэтому `emit: {to: sensors}` и `process: sensors` работают и для связи, и для
  композиции, без отдельного синтаксиса.
- `DomainObject.linked(name)` в [Model.java](src/main/java/ru/spbsetu/moipis/model/Model.java)
  делает то же для снимков, которые видит `Conditions`.

В модели: `sensors`/`batteries` с `unique: true, reverse: owner`. Датчик шлёт
`node_fault` по связи `owner`, аппарат принимает его обработчиком
`on_event: node_fault, sources: [sensors, batteries]`.

Проверки: `ExtensionTests.uniqueCompositionRejectsAMemberOwnedTwice`,
`ExtensionTests.reverseRelationLetsAMemberAddressItsOwner`.

### 2.5 Журнальные метаданные в логе

Поле `metadata` команды разбирается в `ProcessService.metadata(...)`
([ProcessService.java:125](src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L125))
и пишется в запись как есть. Правило: метаданные принадлежат **команде**, а не
доставке события — в `step(...)` они подставляются только когда `event == null`.
Это позволяет по логу отличить подпись исполнителя от автоматической реакции узла.

В модели так передаются дата, вид ТО, текст замечания и дата пуска; в объектах этих
полей нет.

Проверки: `ExtensionTests.metadataIsRecordedWithTheCommandAndNeverWithDeliveries`,
`ExtensionTests.rejectedCommandsStillCarryTheirMetadata`,
`ExtensionTests.jsonLinesKeepsMetadataAndMeasurementChanges`,
`MedTechJournalTests.februaryRowOfTheJournalUnfoldsIntoOnePlannedCycle`.

### 2.6 Обработчик события от нескольких источников

`Transition.sources` (`List<String>`) рядом с одиночным `source`;
`Transition.allowedSenders()` возвращает список связей, и `ProcessEngine.deliver`
проверяет «отправитель входит хотя бы в одну из них». Это убирает дублирование
обработчика, когда у владельца два разных типа узлов.

Старые модели с `source` работают без изменений: `allowedSenders()` возвращает
список из одного элемента.

### 2.7 Мутабельное состояние объекта

Раньше `Catalog` хранил неизменяемые `Model.DomainObject`. Теперь конфигурация
остаётся неизменной, а значения живут в `ObjectState`
([ObjectState.java](src/main/java/ru/spbsetu/moipis/model/ObjectState.java)).
`Catalog.state(id)` отдаёт живое состояние движку, `Catalog.object(id)` — снимок
для условий и REST. Это разделение «конфигурация / состояние» и есть причина, по
которой замеры можно менять, не трогая YAML.

---

## 3. Паттерны и где они в коде

| Паттерн | В чём заключается | Где проявляется |
|---|---|---|
| **Реестр стратегий** (Strategy + Registry) | Агрегатор выбирается по имени из отображения функций | `Conditions` — поле `aggregates` и конструктор с `Map<String, Function<List<Boolean>, Boolean>>` ([Conditions.java:29](src/main/java/ru/spbsetu/moipis/process/Conditions.java#L29), [Conditions.java:42](src/main/java/ru/spbsetu/moipis/process/Conditions.java#L42)) |
| **Интерпретатор** | Конфигурация компилируется в дерево выражений один раз, вычисляется на каждой команде | `Conditions.compile(...)` и `Expression.evaluate(...)`; `ProcessEngine` хранит `IdentityHashMap<Transition, Expression>` |
| **Команда** (Command) | Запрос превращается в объект с методом `execute` | `ProcessService.Command` + `Start`/`Action` ([ProcessService.java:161](src/main/java/ru/spbsetu/moipis/process/ProcessService.java#L161)) |
| **Шаблонный метод / hooks** | Общий каркас шага, различаются только источники значений | `ProcessEngine.stage(...)` объединяет `values` команды и `set` перехода в один проход проверки, `Staged.applyTo(...)` применяет результат |
| **Композит** (Composite) | Узел и владелец — равноправные объекты с процессами, связи образуют дерево | `sensors`/`batteries` + `reverse: owner`; события `maintenance_started`, `node_fault`, `return_for_recheck` |
| **Наблюдатель** (Observer) | Успешный переход публикует событие, подписчики реагируют своими переходами | `Transition.emit` → очередь `ProcessService.Pending` → `ProcessEngine.deliver` |
| **Снимок / разделение состояния** (Memento-подобное) | Неизменяемый снимок для чтения, живое состояние для записи | `ObjectState.snapshot()` и `Catalog.object(...)` против `Catalog.state(...)` |
| **Неизменяемый снимок результата** (Value Object) | Запись аудита — неизменяемый record с `before`/`after` | `ProcessEngine.Change`, `ProcessEngine.Outcome`, `ProcessService.Result` |
| **Спецификация** | Условие перехода — отдельный объект-предикат, комбинируемый в ДНФ | `Model.Predicate` + `Conditions.compileTerm(...)` |
| **Фабрика** | Объекты поднимаются из конфигурации с наследованием и значениями по умолчанию | `Catalog` (конструктор → `loadObjects` → `resolveParameters`) |
| **Очередь заданий** (FIFO) | События доставляются после команды в порядке создания | `ProcessService.send(...)` с `ArrayDeque<Pending>` |

Отдельно про **инверсию зависимостей**: `AuditLog` — интерфейс, `AuditLog.JsonLines`
— реализация, `ProcessService` принимает его через конструктор. Тесты подставляют
`log::add`, продакшен — файл. Это сохранено с 3-1-1 и расширено: `ProcessService`
теперь не знает, что в записи появились `metadata` и `changes`.

---

## 4. Карта изменений по файлам

| Файл | Что изменилось |
|---|---|
| `model/Model.java` | `Parameter`: `writable`, `unique`, `reverse`; `Template`: `update_roles`, `inherit`; `Transition`: `sources`, `roles`, `set`, `allowedSenders()`; `DomainObject.linked(...)` читает и связи, и состав |
| `model/ObjectState.java` | **Новый.** Живые значения и связи объекта, `snapshot()`, `members(name)`, `addLink(...)` для обратных связей |
| `model/Catalog.java` | Хранит `ObjectState`; `template(...)` ищет унаследованный шаблон; `validateLinks()`, `generateReverseLinks()`; `compositions(...)`, `parameter(...)`, `isScalar(...)` |
| `process/ProcessEngine.java` | `Outcome` и `Change`; `execute(..., values)`; атомарный шаг `stage(...)`/`Staged.applyTo(...)`; условие на снимке с новыми значениями; роли перехода проверяются для каждого кандидата; `sources` в `deliver(...)` |
| `process/ProcessService.java` | Поля `values` и `metadata` команды; `changes` и `metadata` в записи; команды возвращают `Outcome` |
| `process/Conditions.java` | Без изменений в логике; работает с `ObjectState.snapshot()` |
| `config/ProcessConfiguration.java` | Модель по умолчанию — `classpath:medtech-tor.yaml` |
| `static/process-app.js` | Наследование шаблонов в UI и фильтре объектов, подпись объекта паспортным номером, редактирование замеров `writable`, отправка `values`, редактор `metadata`, перезагрузка карточки после команды, фильтрация действий по ролям перехода |
| `static/index.html`, `static/style.css` | Блок «Метаданные команды», подсказка о требуемой роли, стили журнальных граф и строки замеров |
| `examples/medtech-tor.yaml` | **Новый.** Модель варианта 1 |
| `src/test/resources/extension-model.yaml` | **Новый.** Синтетическая модель механизмов ядра |
| `src/test/java/.../ExtensionTests.java` | **Новый.** 20 тестов новых механизмов, атомарности и условий |
| `src/test/java/.../MedTechJournalTests.java` | **Новый.** 14 тестов варианта 1, включая разрешение унаследованного шаблона для GUI |
| `src/test/java/.../JournalReplayTests.java` | **Новый.** 7 тестов: сквозной прогон пяти строк в настоящий JSONL и регрессии найденных дефектов |
| `docs/configuration.md`, `docs/variant-medtech-tor.md` | **Новый контракт и предметные схемы**; таблица «графа бланка → поле лога» |
| `TASK_3-2_EXPLANATION.md` | Этот разбор |

Обратная совместимость обеспечена перегрузками конструкторов record-ов
(`Template`, `Transition`) и необязательностью всех новых полей: старые YAML
`order-review.yaml`, `process-model.yaml`, `engine-model.yaml` не правились.

---

## 5. Как прогнать сценарий

```bash
./gradlew test        # 78 тестов, включая сквозной прогон журнала и механизмы ядра
./gradlew bootRun     # по умолчанию examples/medtech-tor.yaml
```

Самый надёжный способ увидеть все пять строк — прочитать тест
`JournalReplayTests.allFiveRowsAreReplayedInChronologicalOrderIntoOneJsonlFile`: он
по одному экземпляру движка проходит журнал целиком, пишет настоящий JSONL через
`AuditLog.JsonLines` и проверяет порядок циклов, даты, `changes` и `parent_id`
доставок. Те же шаги воспроизводятся вручную.

Запустите приложение с отдельным файлом аудита:

```powershell
$env:MOPS_MODEL = 'classpath:medtech-tor.yaml'
$env:MOPS_AUDIT = "logs/demo-$([guid]::NewGuid()).jsonl"
.\gradlew.bat bootRun --args="--server.address=127.0.0.1 --server.port=39743"
```

Во втором окне объявите помощника и запустите изделия (Раздел 1 журнала):

```powershell
$api = 'http://127.0.0.1:39743/api/processes'
function Send-MopsStep($user, $object, $action, $values = @{}, $metadata = @{}) {
    $cmd = [ordered]@{type = 'action'; user = $user; object = $object}
    if ($action -eq 'start') { $cmd.type = 'start' } else { $cmd.action = $action }
    if ($values.Count) { $cmd.values = $values }
    if ($metadata.Count) { $cmd.metadata = $metadata }
    $body = [Text.Encoding]::UTF8.GetBytes(($cmd | ConvertTo-Json -Depth 6))
    $r = Invoke-RestMethod "$api/commands" -Method Post -ContentType 'application/json' -Body $body
    "{0,-12} {1,-20} {2,-8} {3}" -f $object, $action, $r.result, $r.state_after
}
Send-MopsStep gromov vent-4012 start
Send-MopsStep titov sensor-dk11 start
Send-MopsStep titov battery-bp04 start
Send-MopsStep titov vent-4087 start
Send-MopsStep titov sensor-dk18 start
Send-MopsStep titov battery-bp08 start
Send-MopsStep gromov vent-5108 start
Send-MopsStep titov sensor-dk25 start
Send-MopsStep titov battery-bp19 start
```

Дальше — пять строк бланка подряд, на тех же объектах.

```powershell
# 12.02.2026, ИВЛ-4012, ТО-1 без дефектов
Send-MopsStep gromov vent-4012 begin_maintenance @{} @{date='12.02.2026'; work='Периодическое ТО (ТО-1)'}
Send-MopsStep titov sensor-dk11 record_measurement @{accuracy=1.2} @{date='12.02.2026'}
Send-MopsStep titov sensor-dk11 calibrate
Send-MopsStep titov battery-bp04 record_measurement @{capacity=92} @{date='12.02.2026'}
Send-MopsStep titov battery-bp04 confirm_charge
Send-MopsStep gromov vent-4012 works_completed @{} @{parts='Фильтр бактериальный — 1 шт.'}
Send-MopsStep lebedeva vent-4012 accept @{} @{decision='Изделие исправно, допущено к эксплуатации'}

# 04.05.2026, ИВЛ-5108: дефект АКБ БП-19, замена модуля
Send-MopsStep gromov vent-5108 begin_maintenance @{} @{date='04.05.2026'; work='Контроль технического состояния'}
Send-MopsStep titov battery-bp19 record_measurement @{capacity=58} @{date='04.05.2026'}
Send-MopsStep titov battery-bp19 report_fault @{} @{remark='Ёмкость БП-19 58 % при норме ≥ 80 %'}
Send-MopsStep titov battery-bp19 take_for_charge
Send-MopsStep titov battery-bp19 replace_module @{} @{parts='Аккумуляторный модуль БП-19 — 1 шт.'}
Send-MopsStep titov sensor-dk25 record_measurement @{accuracy=1.8} @{date='04.05.2026'}
Send-MopsStep titov sensor-dk25 calibrate
Send-MopsStep gromov vent-5108 works_completed
Send-MopsStep karpov vent-5108 accept @{} @{decision='Дефект АКБ устранён, допущен к эксплуатации'}

# 19.07.2026, ИВЛ-4087: дефект ДК-18, подпись Титова как сервисного инженера
Send-MopsStep titov vent-4087 begin_maintenance @{} @{date='19.07.2026'; work='Периодическое ТО (ТО-2)'}
Send-MopsStep titov sensor-dk18 record_measurement @{accuracy=6.4} @{date='19.07.2026'}
Send-MopsStep titov sensor-dk18 report_fault @{} @{remark='Погрешность ДК-18 6,4 % выше 3,0 %'}
Send-MopsStep titov sensor-dk18 take_for_calibration
Send-MopsStep titov sensor-dk18 replace_cell @{accuracy=1.1} @{parts='Электрохимическая ячейка ДК-18 — 1 шт.'}
Send-MopsStep titov sensor-dk18 calibrate
Send-MopsStep titov battery-bp08 confirm_charge
Send-MopsStep titov vent-4087 works_completed @{}
Send-MopsStep sokolova vent-4087 accept @{} @{decision='После калибровки датчика допущен к эксплуатации'}

# 14.09.2026, ИВЛ-4012: внеплановый ремонт, отказ и возврат на доработку
Send-MopsStep lebedeva vent-4012 request_repair @{} @{date='14.09.2026'; work='Внеплановое ТО (текущий ремонт)'}
Send-MopsStep gromov vent-4012 adjust_device @{volume_deviation=12.4} @{remark='Отклонение объёма 12,4 % выше 10 %'}
Send-MopsStep titov sensor-dk11 record_measurement @{accuracy=4.8} @{remark='Погрешность ДК-11 4,8 % выше 3,0 %'}
Send-MopsStep gromov vent-4012 works_completed
Send-MopsStep lebedeva vent-4012 accept @{} @{decision='Отказ: замеры вне допуска'}   # rejected
Send-MopsStep lebedeva vent-4012 return_for_rework @{} @{remark='Чистка клапана выдоха и калибровка ДК-11'}
Send-MopsStep titov sensor-dk11 replace_cell @{accuracy=1.4}
Send-MopsStep titov sensor-dk11 calibrate
Send-MopsStep gromov vent-4012 adjust_device @{volume_deviation=3.8} @{parts='Мембрана клапана выдоха — 1 шт.'}
Send-MopsStep titov battery-bp04 record_measurement @{capacity=88} @{date='14.09.2026'}
Send-MopsStep titov battery-bp04 confirm_charge
Send-MopsStep gromov vent-4012 works_completed
Send-MopsStep lebedeva vent-4012 accept @{} @{decision='Дефекты устранены, допущен к эксплуатации'}

# 03.11.2026, ИВЛ-5108: повторное ТО-1 без дефектов
Send-MopsStep titov vent-5108 begin_maintenance @{} @{date='03.11.2026'; work='Периодическое ТО (ТО-1)'}
Send-MopsStep titov vent-5108 adjust_device @{volume_deviation=7.0}
Send-MopsStep titov sensor-dk25 record_measurement @{accuracy=1.5} @{date='03.11.2026'}
Send-MopsStep titov sensor-dk25 calibrate
Send-MopsStep titov battery-bp19 record_measurement @{capacity=91} @{date='03.11.2026'}
Send-MopsStep titov battery-bp19 confirm_charge
Send-MopsStep titov vent-5108 works_completed @{} @{parts='Не менялись'}
Send-MopsStep karpov vent-5108 accept @{} @{decision='Изделие исправно, допущено к эксплуатации'}
```

Прочитайте журнал:

```powershell
$file = Get-ChildItem logs/demo-*.jsonl | Sort-Object LastWriteTime -Descending | Select-Object -First 1
$rows = Get-Content $file.FullName -Encoding UTF8 | ForEach-Object { ConvertFrom-Json $_ }
$rows | Where-Object { $_.changes } |
    ForEach-Object { $_.changes | ForEach-Object { "{0}:{1}->{2}" -f $_.parameter, $_.before, $_.after } }
$rows | Where-Object kind -eq 'command' | Group-Object result
```

Ожидаемый итог ручного прогона: 54 принятых команды и **один** ожидаемый отказ —
сентябрьская приёмка с замерами вне допуска (строка `accept` от `lebedeva` перед
`return_for_rework`). Все 14 доставок событий приняты, у каждой заполнен `parent_id`,
а `metadata` есть только у записей `command`. Изменения замеров идут в порядке
журнала: `capacity:58->96`, `accuracy:6.4->1.1`, `volume_deviation:4.2->12.4`,
`accuracy:1.2->4.8`, `accuracy:4.8->1.4`, `volume_deviation:12.4->3.8`,
`capacity:92->88`, `volume_deviation:8.5->7`, `accuracy:1.8->1.5`,
`capacity:96->91`.

Что показывает этот прогон:

- `report_fault` узла `battery-bp19`, который уже находится в `charging`, принимается
  и владелец всё равно получает `maintenance_started` — отказа доставки после
  обнаружения дефекта больше нет (раньше он был при `fault`);
- `adjust_device` записывает `12.4` при допуске 10 %, потому что `min`/`max` — это
  допуск, а не запрет записи: дефект должен попасть в журнал;
- `accept` отклоняется, пока `volume_deviation` и `accuracy` вне допуска, и тот же
  шаг проходит после исправления — условие считается по текущим значениям, а не по
  тем, что были до команды;
- Титов подписывает работы в июле и ноябре как сервисный инженер, а Лебедева и
  Карпов принимают их как представители медорганизации; инженер не может принять
  работы, а принимающий — подписать их за исполнителя.

Отрицательные проверки сосредоточены в `MedTechJournalTests`
(`acceptanceRequiresEveryNodeToBeServiceableAndCalibrated`,
`visualCheckAloneIsNotEnoughForAcceptance`,
`offToleranceMeasurementIsRecordedAndThenBlocksAcceptance`,
`acceptanceNeedsPassportDataAndAFullComposition`,
`aNodeMayOnlyBeStartedByTheMetrologist`) и в `JournalReplayTests`
(`theConfirmationOfANodeIsJudgedByTheValueItWrites`,
`twoSignaturesAreNeededAndTheInspectorCannotSignTheWork`,
`criticalMeasurementsStayInTheJournalEvenWhenTheyAreRejected`).

---

## 6. Границы доработки

Выполнено намеренно **не** всё, что технически возможно:

- нет восстановления состояния из лога при перезапуске — задание это исключает;
- нет таймеров ППР, расчёта человеко-часов и складского учёта запчастей;
- нет печати бланка из JSONL: соответствие «графа → поле лога» описано таблицей
  в `docs/variant-medtech-tor.md`;
- `ProcessEngine` по-прежнему ничего не знает о ТОиР: ни одного названия класса,
  параметра или состояния журнала в коде ядра нет. Это проверяет
  `MedTechJournalTests.journalScenarioIsIndependentOfClassNamesInTheEngine`.

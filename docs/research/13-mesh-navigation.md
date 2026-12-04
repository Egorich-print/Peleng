# 13 — Меш-навигация: Meshtastic, MeshCore, Reticulum

> Статус: план. Дата: 2026-12-04.
> Проверено: сайт Colorado Mesh, mesh-client, лицензии репозиториев, BLE UUID и
> protobuf-протокол Meshtastic, настройки position broadcast.
> Не проверено: формат позиции MeshCore, лицензия Reticulum, поведение на V4 с GPS.

## Вопрос

Можно ли использовать точки Reticulum/MeshCore/Meshtastic для навигации, например
через Heltec V4 с GPS, подключённую по Bluetooth? Нужна ли кастомная прошивка?

## Короткий ответ

Да, но только как **слой целей**, и только приём. «Colorado Mesh» — сообщество, а не
прошивка: на ноде один стек (Meshtastic, MeshCore или Reticulum), телефон говорит с
ним по BLE. Кастомная прошивка для приёма не нужна. Передача позиции запрещена
владельцем и противоречит контракту Peleng.

## Что проверено

- coloradomesh.org: три сети — Meshtastic, MeshCore, Reticulum; отдельные страницы и
  карта покрытия; wiki с железом, включая Heltec LoRa32 V4.
- mesh-client (Colorado-Mesh/mesh-client): настольное приложение для трёх сетей по
  BLE/USB/TCP/MQTT. Лицензия **GPL-3.0** — код не копировать, только поведение.
- MeshCore: MIT, multi-hop LoRa, companion-ноды. BLE — Nordic UART: сервис
  `6E400001-B5A3-F393-E0A9-E50E24DCCA9E`, запись `6E400002`, уведомления
  `6E400003`. Companion-протокол: `CMD_APP_START` (1) → self info;
  `CMD_GET_CONTACTS` (4) → `RESP_CONTACTS_START` (2), `RESP_CONTACT` (3) с
  `gps_lat/gps_lon`, `RESP_CODE_END_OF_CONTACTS` (4). В advert есть
  `ADV_LATLON_MASK 0x10` и `int32 _lat/_lon` — позиция ноды в эфире.
- Reticulum: RNode/LoRa, LXMF; лицензия на GitHub — **NOASSERTION**, до проверки не
  использовать как код.
- Meshtastic BLE: сервис `6ba1b218-15a8-461f-9fa8-5dcae273eafd`, protobuf-поток
  `ToRadio`/`FromRadio`; позиции — Position-пакеты; broadcast по умолчанию 15 минут,
  Smart Broadcast включён.
- Heltec WiFi LoRa 32 V4.3: ESP32-S3 + SX1262; GPS на плате нет, у владельца —
  внешний модуль.
- Нода владельца работает около 850 МГц. BLE-интеграции диапазон не мешает, но
  для московской MeshCore-сети регион/канал ноды должны совпадать с сетью;
  если 850 не 868, нода может не слышать соседей.

## Роли и вердикт

| Роль | Что даёт | Вердикт |
|---|---|---|
| Точки других нод, waypoint'ы | цели «вести к узлу», оффлайн | да, главная ценность |
| Своя позиция от ноды | позиция с частотой вещания | слабо: не замена GPS |
| Канал данных (тайлы, маршруты) | — | нет: единицы кбит/с |
| Позиционирование по LoRa | — | нет: нет дальномеров |

## Архитектура (0.8, Meshtastic)

    MeshBridge (интерфейс)
      ├─ MeshCoreAdapter    (0.8: NUS BLE, companion CMD_GET_CONTACTS, gps_lat/lon)
      ├─ MeshtasticAdapter  (0.9: BLE GATT, protobuf FromRadio/ToRadio)
      └─ ReticulumAdapter   (последним; LXMF, если позиции вообще будут)

- `MeshBridge`: connect/disconnect, поток узлов, без метода sendPosition.
- `MeshtasticAdapter`: GATT-подключение, подписка на FromRadio/FromNum, локальный
  `want_config` для списка узлов, разбор Position/NodeInfo, обновление NodeStore.
- `NodeStore`: `id, name, lat, lon, timeMs, precisionBits, hops, lastSeenMs`;
  возраст и точность обязательны.
- UI: слой «МЕШ», узлы с возрастом; «ВЕСТИ К УЗЛУ» строит пешеходный маршрут до
  последней известной точки; своя позиция от ноды — с пометкой «ОТ НОДЫ».
- Гейт: источник MESH не выше подсказки, GNSS не подменяет.
- Разрешения: BLUETOOTH_SCAN/CONNECT; интернет не нужен; пакет данных не меняется.

## Приватность

- Peleng не отправляет позицию и телеметрию: в адаптере нет такой операции.
- Нода вещает сама: Meshtastic по умолчанию раз в 15 минут. Чтобы не вещала —
  настраивается на ноде (`position.position_broadcast_smart_enabled false`,
  интервал/фиксированная позиция). Peleng это не контролирует и сообщает в UI.
- MQTT на ноде — отдельный канал утечки в интернет; должен быть выключен.
- Метаданные в эфире: id, позывной, время, примерное место. Это не анонимно.

## Этапы и приёмка

**0.8 — приём MeshCore.**
- BLE NUS-подключение, `CMD_APP_START`, `CMD_GET_CONTACTS`, разбор
  `RESP_CONTACT` с `gps_lat/gps_lon` и временем; обновления по advert'ам.
- Слой «МЕШ» на карте, «вести к узлу» от текущей/ручной позиции.
- AC: 5 узлов с возрастом и точностью; маршрут к узлу строится; ни одного пакета
  передачи позиции (по коду и по логу ноды); интернет выключен; регион ноды
  совпадает с московской сетью.

**0.9 — приём Meshtastic.** BLE GATT, protobuf `ToRadio/FromRadio`; AC аналогично.

**1.0 — Reticulum.** Только если позиции есть как LXMF-сообщения и лицензия
проверена; иначе не обещать.

## Риски и неизвестное

- Частота позиций зависит от advert-интервала MeshCore (и 15-минутного
  broadcast в Meshtastic): для пешехода это цель, а не трекинг.
- Диапазон ноды: 850/868 МГц должен совпадать с местной сетью; Peleng это не
  настраивает и не проверяет по радио.
- Спуфинг: в Meshtastic позиция не подписана; гейт должен это учитывать.
- BLE-фон: ограничения сканирования и повторных подключений; нужен явный сеанс.
- Энергия: BLE-соединение и LoRa-приём; замер на телефоне.
- Лицензии: mesh-client GPL-3.0 (референс), Reticulum NOASSERTION (не трогать код).
- Кастомная прошивка с тремя стеками на одном радио — не планируется.

## Источники

- https://coloradomesh.org/ , https://wiki.coloradomesh.org/
- https://colorado-mesh.github.io/mesh-client/
- https://meshtastic.org/docs/development/device/client-api/
- https://meshtastic.org/docs/configuration/radio/position/
- https://github.com/meshcore-dev/MeshCore
- https://reticulum.network/manual/
- https://heltec.org/project/wifi-lora-32-v4/

## Проверено на MeshCoreTel (2026-12-04)

Регион MOW, страница радионастроек:

| Параметр | Значение |
|---|---|
| Частота | 868.731 МГц |
| Полоса | 62.5 кГц |
| Spreading Factor | 7 |
| Coding Rate | 7 |
| Хэш пути | 2 байта |
| Регион / локальные | MOW — Москва / ru |

Нода владельца `A5BBE815…24FFB` («UVAO MARYNO 3», Heltec V4.3 OLED):

- прошивка `v1.16.0-meshcoretel-observer-20260806-050001-460d254f` — **observer**;
- аптайм 45 д 13 ч, батарея 4.26 В, шум −88 дБм, ошибки 0;
- 7 связей, соседи на 0.4–8.8 км (UVAO Maryno 2, BR33, Perovskoe2 и др.).

Следствие: observer/repeater не отдаёт companion-протокол по BLE. Для 0.8 нужна вторая
такая же нода, прошитая **companion**-прошивкой MeshCore с теми же региональными
параметрами. Репитер остаётся как есть — его перепрошивка сломала бы покрытие.


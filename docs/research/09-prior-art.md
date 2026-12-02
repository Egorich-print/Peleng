# 09 — Похожие открытые проекты и что из них брать

> Статус: исследование prior art. Дата: 2026-12-02.
> Проверено: лицензии по GitHub API и LICENSE-файлам репозиториев.
> Не проверено: качество кода и пригодность к переносу — решается спайком.

## Вопрос

Какие открытые проекты уже делают то же самое, под какими лицензиями, и что
из них можно взять, чтобы Peleng остался открытым **под одной лицензией**,
которая обязывает форки сохранять имя автора.

## Короткий ответ

По отдельности каждый слой Peleng уже существует; полного совпадения нет.
Почти всё, что стоит брать, лицензировано Apache-2.0, MIT или BSD — это
совместимо с сильной копилефт-лицензией. Проекты под GPL-3.0 берём как
референс, а не как код, иначе «одна лицензия» перестаёт быть одной.

## Обзор

| Проект | Лицензия | Что делает | Отношение к Peleng |
|---|---|---|---|
| **Organic Maps** | Apache-2.0 | оффлайн OSM, навигация, поиск, треки; без трекеров | ближайший конкурент по духу; 2D, нет trust-гейта и транспорта |
| **CoMaps** | Apache-2.0 | активный community-форк Organic Maps | то же, что Organic Maps; смотреть как на живую ветку |
| **OsmAnd** | GPL-3.0 | оффлайн OSM, профили, 3D-здания и 3D-рельеф (плагин) | самый функциональный; код GPL, ассеты CC-BY-NC-ND |
| **Trail Sense** | MIT | полностью оффлайн-навигация на сенсорах, маяки, тропы | эталон сенсорного UX и дисциплины «без интернета» |
| **Transito** | GPL-3.0 | GTFS-фиды, роутинг на устройстве оффлайн | прямой аналог транспортной части |
| **MonTransit** | Apache-2.0 | оффлайн-расписания GTFS (Kotlin) | модель данных и UX расписаний |
| **Transportr** | GPL-3.0 | мультимодальные маршруты через онлайн-API агентств | не оффлайн; идеи интерфейса |
| **OpenTripPlanner** | LGPL-3.0 | GTFS + OSM, мультимодальный роутинг (Java) | алгоритмы; на Android слишком тяжёл |
| **BRouter** | MIT | оффлайн OSM-роутер с рельефом, Java + Android | веса профилей и стоимость маршрута |
| **GraphHopper** | Apache-2.0 | OSM-роутинг, Java, есть Android APK | пешеходные тест-кейсы, ограничения поворотов |
| **Valhalla** | MIT | OSM-роутинг, мобильные тайлы | идея упаковки тайлов, не встраивать |
| **wayfarer** | Apache-2.0 | Rust-движок оффлайн-роутинга по OSM-пакетам | **главный кандидат на ядро роутинга** |
| **MapLibre Native** | BSD-2-Clause | рендер карты | уже выбран (ADR-004) |
| **beaconDB** | public domain (данные) | база Wi-Fi/BLE/сот: 140 млн сетей | закрывает дыру §01, но экспериментально |
| **WiGLE** | BSD-3-Clause (клиент) | wardriving-клиент и база | сбор собственных отпечатков |
| **WiFi-RTT-Trilateration** | MIT | демо трилатерации по 802.11mc | образец кода для RTT |
| **GNSSAlarm** | кода нет | детекторы глушения/спуфинга из статьи ION | научный референс, не код |
| **MockLocationDetector** | MIT | детект mock-локаций | малая часть trust-гейта |
| **Flock-You** | без лицензии | контр-наблюдение, GNSS-детекторы | идеи; код брать нельзя |
| **OSM2World** | MIT | 3D-модели из OSM | если понадобится оффлайн-3D, не для мобильного рендера |
| **gpui-mobile** | GPL-3.0 / AGPL-3.0 / Apache-2.0 | GPUI на Android | оболочка под гейтом S2; брать вариант Apache-2.0 |

## Что берём

### Зелёный список: код совместим с AGPL

| Компонент | Что именно | Как |
|---|---|---|
| **wayfarer** (Apache-2.0) | роутинг по OSM-пакетам: маршруты, матрицы, map matching | подключить как зависимость, оценить в S1 |
| **MonTransit** (Apache-2.0) | разбор GTFS, модель расписаний, UX оффлайн-таблиц | портировать модель и тесты |
| **Organic Maps / CoMaps** (Apache-2.0) | упаковка регионов, поиск, оффлайн-UX | идеи и отдельные модули; C++-движок не тащить |
| **Trail Sense** (MIT) | сенсорный UX, маяки, режим «сеть запрещена» | идеи + отдельные Kotlin-приёмы |
| **BRouter** (MIT) | веса профилей, стоимость с рельефом | алгоритмы, не Java-код |
| **GraphHopper** (Apache-2.0) | тест-кейсы пешеходной маршрутизации | тесты и краевые случаи |
| **WiFi-RTT-Trilateration** (MIT) | мультилатерация по дальностям RTT | адаптировать код |
| **WiGLE** (BSD-3) | сбор Wi-Fi/BLE-отпечатков | использовать как инструмент съёмки |
| **MockLocationDetector** (MIT) | обработка mock-флага | идеи/фрагмент |
| **MapLibre** (BSD-2) | рендер | уже |
| **gpui-mobile** (Apache-2.0) | UI-слой, если пройдёт S2 | зависимость |

### Жёлтый список: GPL-3.0, только референс

| Проект | Почему не код | Что взять |
|---|---|---|
| **OsmAnd** | GPL-3.0 на код + CC-BY-NC-ND на ассеты | подход к 3D-зданиям и рельефу |
| **Transito** | GPL-3.0; совмещение возможно, но тянет свои условия | схему оффлайн-роутинга GTFS |
| **Transportr** | GPL-3.0; онлайн-API | UX выбора маршрута |
| **OpenTripPlanner** | LGPL-3.0; Java-сервер | алгоритмы, не код |

Причина одна: GPL-3.0 можно совместить с AGPL-3.0 (GPLv3 §13), но части
остаются под GPL-3.0. Это уже не «одна лицензия», а зоопарк условий.

### Красный список

- **Flock-You** — в репозитории нет файла лицензии. Код брать нельзя, только идеи.
- **Ассеты OsmAnd** — CC-BY-NC-ND: запрещает производные и коммерческое
  использование. В AGPL-проект не годятся.
- **Карты Organic Maps** — отдельная лицензия на данные, не Apache-2.0.
  Свои тайлы генерируем из OSM под ODbL.
- **Данные WiGLE** — свои условия использования, отличные от лицензии клиента.

## Совместимость с AGPL-3.0

| Лицензия компонента | Можно включить в проект? | Условие |
|---|---|---|
| Apache-2.0 | да | сохранить NOTICE и SPDX |
| MIT / BSD-2 / BSD-3 / ISC | да | сохранить копирайт |
| GPL-3.0 | технически да | части остаются GPL-3.0; для «одной лицензии» — нет |
| LGPL-3.0 | да, со сложностями | статическая линковка в Rust создаёт обязанность релинка |
| CC-BY-NC-ND | нет | некоммерческая и без производных |
| Без лицензии | нет | по умолчанию все права защищены |
| ODbL (данные OSM) | данные, не код | отдельная лицензия; атрибуция и share-alike на производную БД |
| public domain / CC0 (beaconDB) | да | атрибуция — добрая воля, не обязанность |

## Что это меняет в исследовании

1. **§01**: утверждение «открытой базы координат Wi-Fi-точек нет» устарело.
   Есть beaconDB (public domain, 140 млн сетей, 4,8 млн маяков, 6,8 млн вышек),
   но она экспериментальная, дампы пока не выложены, API есть.
2. **§03**: 2.5D — не уникальный дифференциатор. У OsmAnd уже есть 3D-здания
   и 3D-рельеф, пусть и в платном плагине.
3. **§04**: оффлайн-роутинг GTFS на устройстве уже сделан в Transito;
   модель расписаний — в MonTransit. Своё писать только там, где их нет.
4. **§07**: wayfarer (Apache-2.0) может заменить собственный роутер —
   это меняет оценку объёма Rust-ядра в меньшую сторону.

## Вывод

Единственная действительно редкая часть Peleng — **гейт доверия, который
отказывается двигать карту**. Всё остальное собирается из существующих
компонентов. Это не удешевляет проект, а делает его выполнимым: меньше
своего кода — больше шансов дойти до работающего приложения.

## Источники

- Organic Maps — https://github.com/organicmaps/organicmaps (LICENSE -> Apache-2.0)
- CoMaps — https://codeberg.org/comaps/comaps (LICENSE -> Apache-2.0)
- OsmAnd — https://github.com/osmandapp/OsmAnd (GPL-3.0); вики — https://wiki.openstreetmap.org/wiki/OsmAnd
- Trail Sense — https://github.com/kylecorry31/Trail-Sense (MIT)
- Transito — https://f-droid.org/packages/ht.sr.git.mil.transito/ (GPL-3.0)
- MonTransit — https://github.com/orgs/mtransitapps/repositories (Apache-2.0)
- Transportr — https://transportr.app/ (GPL-3.0)
- OpenTripPlanner — https://www.opentripplanner.org/ (LGPL-3.0)
- BRouter — https://github.com/abrensch/brouter (MIT)
- GraphHopper — https://github.com/graphhopper/graphhopper (Apache-2.0)
- Valhalla — https://github.com/valhalla/valhalla (MIT)
- wayfarer — https://github.com/Limina-Agency/wayfarer (Apache-2.0)
- MapLibre — https://github.com/maplibre/maplibre-native (BSD-2-Clause)
- beaconDB — https://beacondb.net/ (public domain)
- WiGLE — https://github.com/wiglenet/wigle-wifi-wardriving (BSD-3-Clause)
- WiFi-RTT-Trilateration — https://github.com/darryncampbell/WiFi-RTT-Trilateration (MIT)
- GNSSAlarm — https://navi.ion.org/content/69/3/navi.537 (кода нет)
- MockLocationDetector — https://github.com/auag0/MockLocationDetector (MIT)
- Flock-You — https://github.com/MaxwellDPS/Flock-You-Android (лицензии нет)
- OSM2World — https://github.com/tordanik/OSM2World (MIT)
- gpui-mobile — https://github.com/itsbalamurali/gpui-mobile (Apache-2.0 в наборе)

> Проверено лицензий: 20; не проверено: качество кода, пригодность к переносу,
> условия данных WiGLE и Organic Maps.
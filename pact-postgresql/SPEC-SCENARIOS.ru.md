# PostgreSQL: примеры деклараций и приёмочные сценарии

Примеры описывают целевой формат DataAccess. Исходные роли, ссылки на Secret, имена схем и идентификаторы бэкендов сохранены. Для примеров принята группа `dad.consultant.ru/v1`. При замене существующего CR сохраните его точные `metadata.name` и `metadata.namespace`. `database` — точное имя базы, всегда передаваемое в PostgreSQL как есть: символы `*`, `?`, `{` и `}` в нём не являются шаблонами и не экранируются. Для `table`, `function` и `procedure` принимается скалярная строка-шаблон; например, `'*'` выбирает все объекты соответствующего типа в указанной схеме. Старый формат селектора-словаря `{glob: ...}` не принимается. В YAML строковые имена и шаблоны заключены в одинарные кавычки.

## Шесть DataAccess на пять баз

| Бэкенд | База | Схема | Роли и результат |
|---|---|---|---|
| `dad-product` | `app_db_1` | `public` | `app_1` владеет базой и схемой, получает EXECUTE на функции и процедуры владельца `postgres` |
| `dad-product` | `app_db_2` | `public` | `app_2` получает CONNECT, CREATE и USAGE схемы, SELECT, INSERT, UPDATE, DELETE на таблицы владельца `postgres` |
| `dad-product` | `app_db_3` | `public` | `app_3` владеет базой и схемой, получает EXECUTE на функции и процедуры владельца `postgres` |
| `dad-odn1` | `shared_db_1` | `public` | `user_1` и `user_2` получают CONNECT, USAGE схемы и SELECT на таблицы владельца `creator_service_1` |
| `dad-product` | `shared_db_2` | `schema_1` | `user_3` получает CONNECT и USAGE схемы |

До первого запуска проверьте полный набор деклараций указанных баз, их владельцев, права PUBLIC и доступ приложений. После удаления последней ссылки на базу PACT очищает управляемые гранты.

```yaml
apiVersion: dad.consultant.ru/v1
kind: DataAccess
metadata: {name: access-app-1, namespace: ns-app-1}
spec:
  identities:
    - backend: dad-product
      name: app_1
      ensure: true
      passwordSecretRef: {name: secret-app-1, key: password}
  resources:
    - dad-product: {database: 'app_db_1', schema: 'public'}
      access:
        - users: [app_1]
          ownership: [database, schema]
    - dad-product: {database: 'app_db_1', schema: 'public', function: '*', owner: 'postgres'}
      access:
        - users: [app_1]
          permissions: {function: [EXECUTE]}
    - dad-product: {database: 'app_db_1', schema: 'public', procedure: '*', owner: 'postgres'}
      access:
        - users: [app_1]
          permissions: {procedure: [EXECUTE]}
---
apiVersion: dad.consultant.ru/v1
kind: DataAccess
metadata: {name: access-app-2, namespace: ns-app-2}
spec:
  identities:
    - backend: dad-product
      name: app_2
      ensure: true
      passwordSecretRef: {name: secret-app-2, key: DB_PASSWORD}
  resources:
    - dad-product: {database: 'app_db_2', schema: 'public'}
      access:
        - users: [app_2]
          permissions: {database: [CONNECT], schema: [CREATE, USAGE]}
    - dad-product: {database: 'app_db_2', schema: 'public', table: '*', owner: 'postgres'}
      access:
        - users: [app_2]
          permissions: {table: [SELECT, INSERT, UPDATE, DELETE]}
---
apiVersion: dad.consultant.ru/v1
kind: DataAccess
metadata: {name: access-app-3, namespace: ns-app-3}
spec:
  identities:
    - backend: dad-product
      name: app_3
      ensure: true
      passwordSecretRef: {name: secret-app-3, key: dbPassword}
  resources:
    - dad-product: {database: 'app_db_3', schema: 'public'}
      access:
        - users: [app_3]
          ownership: [database, schema]
    - dad-product: {database: 'app_db_3', schema: 'public', function: '*', owner: 'postgres'}
      access:
        - users: [app_3]
          permissions: {function: [EXECUTE]}
    - dad-product: {database: 'app_db_3', schema: 'public', procedure: '*', owner: 'postgres'}
      access:
        - users: [app_3]
          permissions: {procedure: [EXECUTE]}
---
apiVersion: dad.consultant.ru/v1
kind: DataAccess
metadata: {name: access-user-1, namespace: ns-user-1}
spec:
  identities:
    - backend: dad-odn1
      name: user_1
      ensure: true
      passwordSecretRef: {name: secret-user-1, key: password}
  resources:
    - dad-odn1: {database: 'shared_db_1', schema: 'public'}
      access:
        - users: [user_1]
          permissions: {database: [CONNECT], schema: [USAGE]}
    - dad-odn1: {database: 'shared_db_1', schema: 'public', table: '*', owner: 'creator_service_1'}
      access:
        - users: [user_1]
          permissions: {table: [SELECT]}
---
apiVersion: dad.consultant.ru/v1
kind: DataAccess
metadata: {name: access-user-2, namespace: ns-user-2}
spec:
  identities:
    - backend: dad-odn1
      name: user_2
      ensure: true
      passwordSecretRef: {name: secret-user-2, key: password}
  resources:
    - dad-odn1: {database: 'shared_db_1', schema: 'public'}
      access:
        - users: [user_2]
          permissions: {database: [CONNECT], schema: [USAGE]}
    - dad-odn1: {database: 'shared_db_1', schema: 'public', table: '*', owner: 'creator_service_1'}
      access:
        - users: [user_2]
          permissions: {table: [SELECT]}
---
apiVersion: dad.consultant.ru/v1
kind: DataAccess
metadata: {name: access-user-3, namespace: ns-user-3}
spec:
  identities:
    - backend: dad-product
      name: user_3
      ensure: true
      passwordSecretRef: {name: secret-user-3, key: password}
  resources:
    - dad-product: {database: 'shared_db_2', schema: 'schema_1'}
      access:
        - users: [user_3]
          permissions: {database: [CONNECT], schema: [USAGE]}
```

Фильтр `owner` проверяет текущего владельца согласно правилам согласования. После передачи объекта другому владельцу набор совпадений может измениться. Нативные `ALTER DEFAULT PRIVILEGES` остаются вне декларативной области PACT, но созданный с их помощью объект участвует в следующей сверке обычных прямых ACL. Для каждого сочетания «база, схема, роль-создатель, тип объекта» проверьте нужные права при создании и после следующего успешного прохода.

## Матрица приёмки

Проверки выполняются на отдельных кластерах PostgreSQL с реальными DataAccess, Secret и контроллером. Проверяйте прямые ACL и запись владельца в каталогах, а также выполняйте запросы под прикладными ролями без привилегированных членств. Для отрицательных проверок исключите права `PUBLIC` и альтернативные пути наследования из тестовой фикстуры. План проверок дополняет [общий контракт](../TESTING.md).

| Сценарий | Критерий приёмки |
|---|---|
| Нулевое число CR при старте | Подготовить в PostgreSQL ACL и базу, отсутствующую во всех текущих ресурсах DataAccess. Запустить контроллер с нулём CR и проверить отсутствие записей и сохранность ACL; повторить после рестарта. Ошибка чтения деклараций также не должна превращаться в пустое желаемое состояние или вызывать записи. |
| Применение шести CR примера | В двух кластерах проверить реальные подключения, права, владельцев пяти баз и отсутствие ошибок в статусе. |
| Ноль совпадений | После создания объекта очередной проход применяет подходящий шаблон без изменения CR. |
| Перенос ссылки из A в B | После подтверждения привязки очистить A. Применить политику B. Успех одной базы сохраняется при сбое другой. |
| Отсутствующая база | Исключить запись по неподтверждённой привязке. Проверить диагностику и повтор после восстановления доступа. |
| Две роли в общей базе | После удаления первой декларации только вторая роль читает таблицу. Удаление второй отзывает оставшиеся гранты. Обе роли сохраняются. |
| Отрицательные проверки прав | `user_3` подключается и видит `schema_1`, но запрос SELECT к тестовой таблице отклонён. `app_2` выполняет четыре заявленные DML-операции на таблице `postgres` и создаёт объект в `public`. Гранты на чужие таблицы и соседнюю схему отсутствуют. |
| Владельцы баз, схем и объектов | Каталоги показывают `app_1` и `app_3` владельцами своих баз и схем. Владельцы дочерних объектов сохраняются. У функций и процедур `postgres` проверены SELECT/CALL с двумя перегрузками каждого вида. Декларация владения, удалённая из актуального состояния, оставляет последнего владельца. |
| Новая база по заявке | Подать DataAccess, явно ссылающийся на базу, до её появления. Убедиться, что PACT ожидает её и не исполняет CREATE DATABASE. Создать БД инфраструктурным процессом и дождаться рабочего подключения и создания объекта без изменения CR. Проверить записи каталога, владельца и ACL, повтор идентичной заявки и поведение при отказе после первого изменения. Ошибка подключения/чтения каталога или конфликт двух владельцев отклоняются до записи и сохраняют согласованную область для повтора. Проверить изоляцию одноимённых БД в разных backend ID. |
| Точные имена и строковые шаблоны | Объявить базы с обычным именем и с буквальными `*`, `?`, `{` или `}` и подтвердить, что PACT передаёт каждое имя базе без интерпретации шаблона. Для таблиц, функций и процедур сравнить точное имя, имя с буквальным `*` и строковый шаблон `'*'`; убедиться, что `{glob: '*'}` отклоняется как неподдерживаемая форма. Проверить выбор только в нужной схеме, несколько перегрузок, отсутствие совпадений, изменение владельца, новый объект после DDL, переименование и удаление с повторным созданием. Для нового объекта зафиксировать, какой запуск согласования даёт грант. |
| Материализованные нативные defaults | Создать объект под ролью, для которой в PostgreSQL настроен `ALTER DEFAULT PRIVILEGES`. До первого прохода зафиксировать полученные им прямые ACL. После успешной сверки подтвердить, что ACL объекта соответствуют текущей PACT-декларации, а само нативное правило `pg_default_acl` осталось без изменений. |
| Предпросмотр | На стабильном каталоге сопоставить SQL полного preview с изменениями ACL. Проверить отсутствие записи при preview. |
| Сервер создаёт разработчик, SCRAM pass-through | Подать до создания сервера точное правило USAGE для приложения. Разработчик с USAGE на dblink_fdw создаёт сервер и беспарольный mapping. После следующей сверки приложение выполняет dblink(text,text) без изменения CR. При переименовании в имя вне селектора прямой грант отзывается, mapping сохраняется; прямой вход в обе БД проверяется в новых сессиях. |
| Контроль совместимости существующего сервера с обычным паролем | Проверить вызов точной перегрузки от роли приложения, локальные CONNECT, USAGE схемы и сервера, EXECUTE функции и удалённые CONNECT/USAGE/SELECT. Использовать заранее созданный сервер и mapping с отдельным удалённым паролем. После отзыва заявленного доступа вызов перестаёт работать, сервер и mapping сохраняются. |
| dblink с SCRAM pass-through | Использовать идентичный готовый verifier на обеих сторонах и mapping с одним именем пользователя. Клиент подключается локальным паролем, удалённый запрос возвращает строку. Проверить несовпадающий и затем ротированный verifier, создание сервера приложением с USAGE на `dblink_fdw` при обоих вариантах владения базой и сохранение сервера и mapping после очистки. |
| Членство и эффективный доступ | Проверить добавление и удаление прямого членства, сохранение независимого пути наследования, очистку явным `[]` и отсутствие изменений при опущенном поле. Сравнить записи `pg_auth_members` с запросом под прикладной ролью. |
| Сбой после записи | Потерять ответ после commit. Перезапустить с сохранённой привязкой и сверить актуальную декларацию без повторной выдачи лишних прав. |

Список конкретных unit и live-проверок, включая их фактическое покрытие и пробелы, ведётся в [TESTING.md](../TESTING.md). Шесть DataAccess примера применяются в PostgreSQL live-сценарии; изолированный recreate-live upgrade rehearsal описан отдельно в [INTEGRATION_TESTS.md](../INTEGRATION_TESTS.md).

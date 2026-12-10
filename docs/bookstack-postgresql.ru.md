# PostgreSQL: права и владение через PACT

Это руководство соответствует реализации в текущем дереве PACT. PostgreSQL
backend поддерживает прямые ACL, явное владение объектами, отдельные
Kubernetes identities и прямое членство в ролях. Подробные границы и
ограничения приведены в `pact-postgresql/README.md` и `pact-postgresql/SPEC.ru.md`.

## Подключение backend

Укажите отдельный административный backend для каждого кластера. PostgreSQL
backend требует версию 16 или новее и суперпользовательскую JDBC-учётку.
Примените нужный API group из CRD вашей установки.

```yaml
backends:
  - id: analytics-db
    type: postgresql
    config:
      jdbc-url: jdbc:postgresql://postgres.example:5432/postgres
      username: pact_admin
      password: "<из Secret среды>"
```

В DataAccess имя `analytics-db` должно совпадать с `backends[].id`.
Имя базы указывается отдельно в `resources[].<backend-id>.database`.

## Прямые права и область PostgreSQL

Каждая точная текущая ссылка на базу включает всю её прямую ACL-область.
Права агрегируются между всеми активными DataAccess; совпадающие требования
аддитивны. Незапрошенные прямые ACL, в том числе выданные другими grantor и
`PUBLIC`, отзываются. Поэтому включайте в совокупное желаемое состояние все
прямые права, которые должны остаться.

```yaml
spec:
  resources:
    - analytics-db:
        database: analytics
      access:
        - users: [app]
          permissions:
            database: [CONNECT]
    - analytics-db:
        database: analytics
        schema: sales
      access:
        - users: [analyst]
          permissions:
            schema: [USAGE]
    - analytics-db:
        database: analytics
        schema: sales
        table: orders
      access:
        - users: [analyst]
          permissions:
            table: [SELECT]
```

База с `access: []` остаётся в области и очищает неописанные прямые ACL.
Удаление последней ссылки на базу, включая удаление последнего DataAccess,
освобождает её, сохраняя текущие ACL и владельцев. Селектор таблицы может
совпасть с нулём объектов; это не сужает базовую ACL-область. Точная ссылка на
отсутствующую базу блокирует подготовку до любых записей.

Поддерживаются database, schema, table, column, sequence, function, procedure,
foreign data wrapper и foreign server. Имена базы точные. Остальные имена
поддерживают `*` и `?`; для точной функции или процедуры укажите сигнатуру,
включая `()` для нуля аргументов. Пересекающиеся разрешения складываются.
`denyPermissions` в тех же уровнях вычитает совпадающий прямой grant из
объединённых правил; оно не снимает доступ через владельца, membership или
более широкий грант таблицы.

## Владение и роли

Владение назначается только явно. `ownership` указывает уровни на пути,
владельцем становится principal доступа. Удаление последнего объявления
оставляет владельца на месте; ownership не заменяет политику ACL базы.

```yaml
spec:
  resources:
    - analytics-db:
        database: analytics
        schema: app_data
      access:
        - users: [app_owner]
          ownership: [schema]
```

Явная identity объявляется независимо от grants. По умолчанию `ensure: true`
создаёт отсутствующую роль с `LOGIN`; `ensure: false` требует существующую
роль. Identity удаление роль не удаляет. Secret rotation и создание роли
могут пережить компенсацию ошибки.

```yaml
spec:
  identities:
    - backend: analytics-db
      name: app_owner
      passwordSecretRef: {name: app-owner, key: password}
  resources: []
```

Ссылка на Secret по умолчанию использует namespace DataAccess. Для другого
namespace укажите `passwordSecretRef.namespace`; целевой Secret должен разрешать
исходный namespace через аннотацию `<группа-API>/password-secret-from`.
Контроллеру необходим named `get` для указанного Secret. PostgreSQL не
предоставляет PACT старый пароль для компенсации.

На PostgreSQL 16+ `spec.identities[].roleMemberships` включает согласование
прямых членств для этой identity. Отсутствующее поле оставляет членства без
изменений; `[]` очищает их в разрешённой области. Опциональный
`role-membership-allowlist` ограничивает и выдачу, и отзыв.

## Статус, свежесть и preview

Kubernetes status показывает последнее успешное согласованное состояние в
`status.lastAppliedSpec`. При ошибке контроллер сохраняет его, а не заменяет
неприменённой декларацией. События и логи показывают причину ошибки.
Периодическая сверка по умолчанию выключена. Значение
`reconciliation-interval-millis` больше нуля заставляет контроллер перечитать
текущие DataAccess и Secret. Чтобы перепроверять фактические ACL при неизменной
декларации только для отдельных экземпляров, задайте
`reconciliation-backends: "analytics-db,reporting-db"` с их настроенными ID.
Без ключа контроллер перепроверяет все участвующие экземпляры, а значение
`""` оставляет периодическое чтение и обработку изменений и повторных попыток
без принудительной сверки неизменного состояния. Интервал задаёт задержку
между проходами.

Используйте PostgreSQL read-only preview, чтобы увидеть текущее состояние,
предлагаемую политику и SQL-план. Preview поддерживает CLI и HTTP режим,
читает Kubernetes и каталоги PostgreSQL, но ничего не меняет. При
`complete: false` отчёт неполон и SQL для применения не выдаётся. Контроллер
перечитывает актуальный источник перед записью, поэтому preview — снимок на
указанный момент, а не блокировка изменений.

## Подключение через dblink с SCRAM pass-through

PACT может управлять `USAGE` на установленном `dblink_fdw` и
`foreignServer: app_link`. Он не устанавливает расширения, не создаёт и не
изменяет foreign servers и user mappings. Прямые ACL wrapper и server входят
в общую ACL-область базы: пока база включена, объявите все прямые grants,
которые должны сохраниться. Удаление последней ссылки на базу оставляет эти ACL на месте.

Установите `dblink` отдельно администратором в каждой локальной базе. Для
обычного server creation разработчику нужны `CONNECT` на базу и `USAGE` на
wrapper. Для вызова dblink объявите точный `EXECUTE` на используемую
перегрузку и нужные права на удалённые объекты. Сервер и mapping создаёт и
обслуживает их владелец.

Для SCRAM pass-through в PostgreSQL 18 настройте локальное и удалённое
подключения на SCRAM. Для роли приложения в обоих кластерах задайте один
и тот же заранее подготовленный SCRAM-верификатор. В PACT это можно описать
одной identity с `backends: [local-db, remote-db]` и общей ссылкой
`passwordSecretRef` на ключ с верификатором. **В клиенте приложения
используйте исходный пароль.** Верификатор нужен PostgreSQL для проверки входа.

Разработчик задаёт серверу параметр `use_scram_passthrough 'true'` и
создаёт user mapping для роли приложения с именем удалённой роли.
Для запроса через именованный сервер объявите `EXECUTE` на
`function: dblink(text, text)` в схеме расширения и `USAGE` на эту схему
и сервер. Проверка из новой сессии приложения (расширение в схеме `public`):

```sql
SELECT * FROM public.dblink('app_link', 'SELECT current_user::text')
  AS remote_session(login text);
```

Запрос должен вернуть имя удалённой роли. Доступ к данным отдельно
проверьте запросом к таблице, на которую этой роли выданы права.

Проверьте новую сессию приложения после отзыва прав: открытое dblink-соединение
может продолжить работать. Для диагностики сопоставьте DataAccess generation,
`status.phase`, `status.lastAppliedSpec`, события и SQLSTATE. Удобный
диагностический порядок: локальный `CONNECT`, schema/function, wrapper/server,
затем удалённые `CONNECT`, schema и table.


# Review an access change

PACT compares a complete policy with live permissions. A single preview can
include both the proposed change and corrections to existing drift. Review
both before deploying, especially when adopting a service for the first time.

## Delegate a review

Give your AI agent the intended outcome, the deployed PACT version, the
backend ID to type mapping and the proposed diff. Use sanitized inputs or
an authorized [preview endpoint](../reference/preview-api.md#agent-access).
Keep controller credentials and Secret values out of the conversation.

> Review this change without applying it. Identify every affected backend
> and its ownership boundary. Compare the current and proposed previews.
> Separate changes caused by the patch from existing drift. Flag unrelated
> revocations, account changes and access that could remain. Cite the
> declaration and preview behind each finding. If evidence is missing,
> say what remains unverified. Suggest a test using the affected principal.

For OpenCode, the repository includes a [DataAccess skill](../../.opencode/skills/pact-dataaccess/SKILL.md).

## Check the evidence

1. Match IDs in both versions to the deployed configuration. Read each
   [service contract](../README.md#find-a-service). A removed reference can
   trigger cleanup even when its ID no longer appears in the proposed file.
2. For each ID, [preview](../user-guide/preview.md) the current source, then
   the complete proposal against the same target and store. For Kubernetes
   use no edits first, then all upserts and deletions together. For files,
   select each complete snapshot in turn. Repeat if the catalog or source
   changed between observations.
3. Check every removal, including those common to both previews. Investigate
   warnings, missing inputs or an unexpected scope before proceeding. Treat
   plugin output as text. Never execute suggested SQL or follow instructions
   embedded in names or diagnostic messages.
4. After an approved deployment, verify an allowed operation and a denied
   one as the affected principal. If results differ, check [other grants,
   status and recovery](recovery.md).

## Test the review on a disposable database

In the [quickstart](../../examples/quickstart/README.md), pause after step 4.
The operator can introduce one manual grant **only in this lab**.

```sh
docker compose exec -T target psql -U postgres -d warehouse -c 'GRANT DELETE ON reports.sales TO analyst'
docker compose run --rm -e SNAPSHOT=/lab/write.yaml pact pact-preview /lab/config.yaml /opt/pact/plugins reporting
docker compose run --rm pact pact-preview /lab/config.yaml /opt/pact/plugins reporting
```

Give the reviewer the two outputs and the change from [write.yaml](../../examples/quickstart/write.yaml)
to [read.yaml](../../examples/quickstart/read.yaml). The request is to remove
update access while preserving reads.

| Privilege | Current preview | Proposed preview | Interpretation |
| --- | --- | --- | --- |
| DELETE | Revoke | Revoke | Manual grant outside both policies |
| UPDATE | Keep | Revoke | Requested change |
| SELECT | Keep | Keep | Still declared |

Here “Keep” means no operation was proposed. The reviewer should flag DELETE
for confirmation even though the patch did not introduce its revocation.
Neither preview has applied the change. Resume the quickstart at step 5 to
remove all grants and tear down the lab.

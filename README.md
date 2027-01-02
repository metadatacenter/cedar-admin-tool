# cedar-admin-tool

Command line tool to administer a CEDAR installation

[![CI](https://github.com/metadatacenter/cedar-admin-tool/actions/workflows/ci.yml/badge.svg?branch=develop)](https://github.com/metadatacenter/cedar-admin-tool/actions/workflows/ci.yml)


## Upgrading an existing store for standalone value constraints

Keep definition and binding writes disabled during the upgrade. Back up both stores first.

1. Check that the new configuration maps `value-constraint` to its own MongoDB collection
   (`value-constraints`). Run `cedarat artifactServer-initDB` to check all five collections and
   add missing unique `@id` indexes. A partial unique index on `pav:previousVersion` in the value
   constraint collection prevents two drafts from claiming one predecessor. Initial drafts have no
   predecessor. Resolve duplicate links and incompatible indexes before retrying.
   On existing stores, run `cedarat artifactServer-backfillValueConstraintReferences` to
   count missing reference lists and unreadable documents. Add `--apply` to index unchanged
   revisions in batches. Repeat the report until both counts are zero. Inspect unreadable
   documents separately. The command keeps their full scan fallback and skips instances.
2. Run `cedarat userProfile-upgradeValueConstraintPermissions` to count eligible accounts.
   Add `--apply` to grant each existing template creator the value constraint permissions
   corresponding to their current field permissions. Repeat the report to verify zero pending
   accounts. Roles and unrelated permissions stay unchanged. Run during a maintenance window,
   then restart services to refresh cached permissions.
3. Verify the artifact store health check and a private draft with two test accounts before
   enabling writes for users. New accounts inherit the permissions from the creator role.

The general graph schema rebuild drops existing indexes and constraints. It is unnecessary for the
permission upgrade. Folder purge refuses a subtree containing value constraints until incoming
references can be checked. Whole-store wipe and full restore still replace the entire store.

## Backing Up and Restoring Value Constraints and Bound Fields

`cedarat impex-exportAll` writes every user, group, category, folder and artifact in the local Neo4j
and MongoDB stores to archives. `cedarat impex-importAll` replaces both stores with the contents of
such an export. Both act directly on the local stores as the configured administrator.

### What a Restore Preserves

A restore brings back users, groups, folders, fields, elements, templates, instances and standalone
value constraints, both draft and published. Each artifact keeps its `@id`, `pav:version`,
`bibo:status`, provenance, `pav:previousVersion` and `pav:derivedFrom`. Folder containment,
ownership and sharing come back through the `CONTAINS`, `OWNS`, `VIEWER_ROLE`, `EDITOR_ROLE`,
`MANAGER_ROLE`, `MEMBEROF` and `PREVIOUSVERSION` arcs.

A value constraint keeps its rules as exported. In JSON, a coded definition combines
`class`, `branch`, `ontology`, `reference` and `intersection` entries in `values`. Its `exclude`
list removes matches from the combined result. On an inline field, `exclusions` on an
ontology apply only to that source. A bound field keeps its `_valueConstraintRef`, its
effective `_valueConstraints` snapshot and its field-local settings.

### Categories

Categories organize artifacts independently of folders. The export writes one archive per category
to a `categories` directory, beside `users`, `groups` and `resources`. Each archive holds the
category's graph node and incoming relationships. These include the parent link, ownership and
access roles for users and groups. The artifact archive holds the category assignment. It
covers fields, elements, templates, instances and value constraints. The
export also writes `export-manifest.json`, which records how many category archives it wrote and
whether it read every category. The export marks the manifest incomplete before writing
archives and marks it complete only after the final successful write. A category directory
without a manifest stops the import. Pause catalog writes during export because reading the
graph and the documents spans multiple requests.

The import rebuilds the tree from the root down after every user, group and artifact is restored.
Each category keeps its original CEDAR ID, name, description, `schema:identifier`, recorded creation
and modification history, parent, owner, roles and assignments. Saved links still resolve after
restore. A category with no recorded owner is assigned to the restoring administrator and reported.

### Checks Before Replacing the Stores

Run a restore on a separate installation first. The import checks archives before clearing either
store. The following conditions stop the import and leave the existing installation intact.

- The export lacks a user with the configured administrator's API key.
- An archive is unreadable, lacks its graph node or document, or contains an unknown arc label.
- The configuration omits a collection for any of the five artifact types, or the store cannot open.
- The unique `@id` index for definitions is missing or unavailable. A restore with successors
  also stops if it cannot use the partial unique index on `pav:previousVersion`.
- The definition fails the CEDAR model checks or the graph and document disagree on status,
  version or predecessor.
- A reference fails to identify an exact published revision in the archive, or a chain of
  references contains a cycle.
- A published `ontology` or `branch` operand lacks a release pin, or a pin has an
  invalid hash or date. This offline check cannot establish that a pinned release exists locally.
  Explicit coded entries can stand alone without a release.
- The predecessor chain has a missing or unpublished predecessor, a fork, a cycle or a
  successor whose version does not increase.
- A binding lacks its exact published definition or its rules disagree with that definition.
  The import checks each schema using the service's artifact reader and rule comparison.
- A schema containing bindings lacks model version `1.7.0`, or a schema without bindings declares it.
- The categories do not form one tree. Causes include a missing or second root, a missing parent, a
  cycle, a parent arc that disagrees with the recorded parent, and two siblings whose names differ
  only in case.
- A category archive is unreadable, lacks its node or arcs, or holds an arc no category receives.
- A category's owner or role names a user or group the export lacks, or a category has two owners.
- An assignment names a category the export lacks, or assigns a folder.
- The manifest is unreadable, comes from a newer tool, records an export that could not read every
  category, or records a number of category archives that the `categories` directory does not hold.
  A missing category directory stops the import if the manifest records any categories.

Archives from before value constraints remain supported. The importer reads each schema separately
after collecting the shared definitions, so the order of files in the export is immaterial.

Archives from before category backup also remain supported. Such an export has neither
`export-manifest.json` nor a `categories` directory. It imports as before without categories, and
the import reports how many recorded assignments it skipped. Run `cedarat graphDb-createGlobalObjects`
afterwards to create a root category and the default category hierarchy.

## Seeding the Default Category Hierarchy

`cedarat graphDb-seedDefaultCategories` creates any missing categories from the packaged six-root
hierarchy (`CDE`, `Curation & Collections`, `Domain`, `Metadata Scope`, `Programs & Consortia`, and
`Standards & Frameworks`) and grants `Everyone` the Classifier role on newly created level-2 open
categories. Existing categories—matched by `schema:identifier` or by parent and case-insensitive
name—keep their name, description, owner and permissions unchanged, so a second run changes nothing.
Pass `--file <path>` to seed from a deployment-specific YAML catalog.

### Restore Order

The artifact store accepts a bound field, element or template only after the exact revision it
references is stored. The import therefore writes folders first, then value constraints, each after
its predecessor, then fields, elements, templates and instances. Arcs follow once every node exists.
Categories come last, each after its parent, followed by their owners, roles and assignments. A
document the store refuses or a category write that fails stops the import, which names the cause.
By then both stores have been emptied, so restore the export again after correcting the cause.

### What a Restore Does Not Bring Back

- The OpenSearch index. Rebuild it with `cedarat search-regenerateIndex` after the restore.
- Keycloak accounts, credentials and realm settings.
- MongoDB and Neo4j indexes and uniqueness constraints. Provision them with
  `cedarat artifactServer-initDB` and the normal graph setup on a fresh target. The general
  graph rebuild drops existing indexes and constraints.
- Terminology server releases and cached expansions.

## Development

Requires Java 21. From a configured CEDAR workspace, build with `cedarcli build java` or run
`./mvnw verify` directly. Setup, build, and operational details are maintained in the
[CEDAR backend runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/BACKEND-RUNBOOK.md).

## Questions

If you have questions about this repository, please subscribe to the [CEDAR Developer Support
mailing list](https://mailman.stanford.edu/mailman/listinfo/cedar-developers).
After subscribing, send messages to cedar-developers at lists.stanford.edu.

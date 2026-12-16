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

`cedarat impex-exportAll` writes every user, group, folder and artifact in the local Neo4j and
MongoDB stores to archives. `cedarat impex-importAll` replaces both stores with the contents of such
an export. Both act directly on the local stores as the configured administrator.

### What a Restore Preserves

A restore brings back users, groups, folders, fields, elements, templates, instances and standalone
value constraints, both draft and published. Each artifact keeps its `@id`, `pav:version`,
`bibo:status`, provenance, `pav:previousVersion` and `pav:derivedFrom`. Folder containment,
ownership and sharing come back through the `CONTAINS`, `OWNS`, `VIEWER_ROLE`, `EDITOR_ROLE`,
`MANAGER_ROLE`, `MEMBEROF` and `PREVIOUSVERSION` arcs.

A value constraint keeps its rules as exported. These include string and numeric rules and the
coded `class`, `branch`, `ontology` and `valueSet` entries with their release pins and per-source
exclusions. A bound field keeps its `_valueConstraintRef`, its effective `_valueConstraints`
snapshot and its field-local settings.

### Checks before replacing the stores

Run a restore on a separate installation first. The import checks archives before clearing either
store. The following conditions stop the import and leave the existing installation intact.

- The export lacks a user with the configured administrator's API key.
- An archive is unreadable, lacks its graph node or document, or contains an unknown arc label.
- The configuration omits a collection for any of the five artifact types, or the store cannot open.
- The unique `@id` index for definitions is missing or unavailable. A restore with successors
  also stops if it cannot use the partial unique index on `pav:previousVersion`.
- The definition fails the CEDAR model checks or the graph and document disagree on status,
  version or predecessor. Composition operators such as `exclude`, `intersection` and `reference`
  are reserved for later work.
- A published `ontology`, `branch` or `valueSet` operand lacks a release pin, or a pin has an
  invalid hash or date. This offline check cannot establish that a pinned release exists locally.
  Explicit coded entries can stand alone without a release.
- The predecessor chain has a missing or unpublished predecessor, a fork, a cycle or a
  successor whose version does not increase.
- A binding lacks its exact published definition or its rules disagree with that definition.
  The import checks each schema using the service's artifact reader and rule comparison.
- A schema containing bindings lacks model version `1.7.0`, or a schema without bindings declares it.

Archives from before value constraints remain supported. The importer reads each schema separately
after collecting the shared definitions, so the order of files in the export is immaterial.

### Restore Order

The artifact store accepts a bound field, element or template only after the exact revision it
references is stored. The import therefore writes folders first, then value constraints, each after
its predecessor, then fields, elements, templates and instances. Arcs follow once every node exists.
A document the store still refuses fails the import, which names its archive. By then both stores
have been emptied, so restore the export again after correcting the cause.

### What a Restore Does Not Bring Back

- Categories and category attachments (`CONTAINSARTIFACT` and the category tree).
- The OpenSearch index. Rebuild it with `cedarat search-regenerateIndex` after the restore.
- Keycloak accounts, credentials and realm settings.
- MongoDB and Neo4j indexes and uniqueness constraints. Provision them with
  `cedarat artifactServer-initDB` and the normal graph setup on a fresh target. The general
  graph rebuild drops existing indexes and constraints.
- Terminology server releases and cached expansions.

#### Questions

If you have questions about this repository, please subscribe to the [CEDAR Developer Support
mailing list](https://mailman.stanford.edu/mailman/listinfo/cedar-developers).
After subscribing, send messages to cedar-developers at lists.stanford.edu.

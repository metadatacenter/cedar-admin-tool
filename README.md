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

#### Questions

If you have questions about this repository, please subscribe to the [CEDAR Developer Support
mailing list](https://mailman.stanford.edu/mailman/listinfo/cedar-developers).
After subscribing, send messages to cedar-developers at lists.stanford.edu.

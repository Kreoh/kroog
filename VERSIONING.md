# Kroog versioning

Kroog uses `UPSTREAM_VERSION-kroog.REVISION`. The major, minor and patch
components identify the latest incorporated upstream Koog release. The Kroog
revision identifies successive releases containing additional fixes and features
on that upstream baseline.

## Choosing the next version

1. Establish the incorporated Koog version from the upstream alignment audit.
2. If that version has changed, use its exact major, minor and patch components
   and reset the Kroog revision to `1`.
3. If the upstream version has not changed, increment the Kroog revision.
4. Check existing tags and published coordinates. Never overwrite a release or
   reuse its tag; choose the next unused revision on the correct upstream base.
5. Update `gradle.properties`, source version documentation and release notes
   together. Keep installation examples on confirmed published coordinates
   until the new artefacts are available and dependency resolution is verified.
   Record additional features, fixes and any compatibility changes.

The current source incorporates Koog `1.4.0` and configures `1.4.0-kroog.1`. A mismatch between the incorporated upstream version and the configured Kroog base blocks release preparation.

| Change | Resulting version |
| --- | --- |
| Incorporate Koog 1.3.0 after the old 1.1.1-based numbering | `1.3.0-kroog.1` |
| Release further Kroog changes on Koog 1.3.0 after revision 1 is published | `1.3.0-kroog.2` |
| Incorporate Koog 1.3.1 | `1.3.1-kroog.1` |
| Incorporate Koog 1.4.0 | `1.4.0-kroog.1` |
| Incorporate Koog 2.0.0 | `2.0.0-kroog.1` |

The upstream semantic version supplies the base. Kroog's suffix is its fork
release convention; it is a prerelease identifier under SemVer ordering.
Do not describe a suffixed version as a plain SemVer final release.

Revision 1 on the Koog 1.4.0 base prepares the changes in the [release notes](CHANGELOG.md#kroog-140-kroog1). The preceding release, `1.3.0-kroog.10`, is published on Maven Central. Installation examples use the previously verified `1.3.0-kroog.2` consumer configuration.

Tag the validated preparation commit before selecting **Squash and merge**. After the PR lands on `master`, dispatch the release workflow from `master` with the same annotated tag. See the [release procedure](PUBLISHING.md#release-preparation).

## Stable modules, beta modules and snapshots

| Publication | Current source version |
| --- | --- |
| Stable modules and annotated release tag | `1.4.0-kroog.1` |
| Beta modules | `1.4.0-beta-kroog.1` |
| Stable module snapshots | `1.4.0-kroog.1-SNAPSHOT` |
| Beta module snapshots | `1.4.0-beta-kroog.1-SNAPSHOT` |

Beta versions are derived automatically. All modules share the same upstream
base and Kroog revision. The stable umbrella is `koog-agents-jvm`; the beta
umbrella is `koog-agents-additions-jvm`. The exact publication set is recorded
in [the JVM inventory](gradle/kroog-jvm-publications.txt).

These are source preparation versions. Availability from Maven Central must
be confirmed separately. Preserve historical release notes, validation records,
published versions and tags when correcting the current version.

See [PUBLISHING.md](PUBLISHING.md) for release preparation, README maintenance,
JVM validation and publication.

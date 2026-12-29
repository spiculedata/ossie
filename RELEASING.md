# Releasing ossie

The repository is a Maven multi-module build. One version, set in three poms, covers all of it:

| Artifact | What it is |
|---|---|
| `bi.saiku.ossie:ossie-parent` | Parent pom (`pom.xml`): dependency versions, plugins, `release` profile |
| `bi.saiku.ossie:ossie-core` | Document model, YAML/JSON reader and writer, migrator (Jackson only) |
| `bi.saiku.ossie:ossie-sql` | Calcite adapter and query engine (depends on `ossie-core`) |

Build requirements: JDK 21 (`maven.compiler.release` 21) and Maven. `mvn verify` runs the tests and
`spotless:check`; run `mvn spotless:apply` to fix formatting.

## Calcite compatibility

`ossie-sql` builds against the Calcite and Avatica versions in the parent pom
(`calcite.version` 1.42.0, `avatica.version` 1.28.0). CI also runs the whole suite against
Calcite 1.41.0 / Avatica 1.27.0, so applications that pin either version are covered. To check
another version locally:

    mvn -B verify -Dcalcite.version=1.41.0 -Davatica.version=1.27.0

When raising the Calcite version, keep the CI job for the previous release
(`.github/workflows/ci.yml`, job `previous-calcite`) pointing at the version consumers still use.

## Workflows

| Workflow | Trigger | What it does |
|---|---|---|
| `.github/workflows/ci.yml` | push to `main`, pull requests to `main` | `mvn -B verify` on Ubuntu and macOS (pom's Calcite), plus `mvn -B verify` on Ubuntu with Calcite 1.41.0 |
| `.github/workflows/publish-snapshot.yml` | push to `main`, manual | `mvn -B -DskipTests deploy` of all modules to GitHub Packages |
| `.github/workflows/release.yml` | GitHub Release published, manual | `mvn -B -P release deploy`: tests, GPG signing, upload to Maven Central |

## GitHub Packages (snapshots, and releases so far)

Every push to `main` deploys the version currently in the poms to
[GitHub Packages for this repository](https://github.com/spiculedata/ossie/packages)
(`distributionManagement` server id `github`, authenticated with the workflow's `GITHUB_TOKEN`).
On `main` that is normally `<next>-SNAPSHOT`. A push whose poms carry a release version deploys
that release instead; this is how `0.1.0` was published (`ossie-parent`, `ossie-core` and
`ossie-sql`).

GitHub Packages does not accept a second upload of the same release version, so move `main` back to
the next SNAPSHOT straight after a release commit.

Consumers resolve from GitHub Packages with a `<server>` entry in `~/.m2/settings.xml` holding a
GitHub token with `read:packages`, and a matching `<repository>` for
`https://maven.pkg.github.com/spiculedata/ossie` in their pom.

## Maven Central

`release.yml` runs on a published GitHub Release (or by hand) and runs
`mvn -B -P release -DskipTests=false deploy`. The `release` profile in `pom.xml`:

- signs the artifacts with `maven-gpg-plugin`;
- uploads them with `central-publishing-maven-plugin` (server id `central`) with
  `autoPublish` set to `false`: the deployment waits in the
  [Central Portal](https://central.sonatype.com/) until someone clicks Publish.

The workflow reads these repository Actions secrets: `CENTRAL_USERNAME` and `CENTRAL_TOKEN`
(a Central Portal user token), `GPG_PRIVATE_KEY` (ASCII-armoured private key) and `GPG_PASSPHRASE`.
Central also needs the `bi.saiku.ossie` namespace verified on the Central Portal and the public
half of the signing key on a public keyserver.

The workflow has not run yet. Treat the first Central release as a trial: check the staged
deployment in the Central Portal before publishing it: all three artifacts with signatures, and
sources and javadoc jars for `ossie-core` and `ossie-sql` (`ossie-parent` is a pom only).

## Cutting a release

Example for `0.2.0`; existing tags have no `v` prefix (`0.1.0`).

1. Make sure `main` is green in CI (both the default build and the Calcite 1.41.0 job).
2. Set the release version in all three poms and open a pull request with it:

       mvn versions:set -DnewVersion=0.2.0 -DgenerateBackupPoms=false

   (or edit `<version>` in `pom.xml` and the `<parent>` version in `ossie-core/pom.xml` and
   `ossie-sql/pom.xml`). Update the version shown in `README.md`.
3. Merge it. `publish-snapshot.yml` deploys `0.2.0` to GitHub Packages.
4. Tag the merge commit `0.2.0` and push the tag.
5. For Maven Central: create a GitHub Release from the tag, which starts `release.yml`, then
   publish the staged deployment in the Central Portal.
6. Open and merge a pull request that sets the next SNAPSHOT (`0.3.0-SNAPSHOT`).

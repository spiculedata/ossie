# Releasing ossie-core

## Snapshots (main branch)

Every push to `main` triggers `.github/workflows/publish-snapshot.yml`
which publishes `bi.saiku.ossie:ossie-core:<version>-SNAPSHOT` to
[GitHub Packages under this repo](https://github.com/spiculedata/ossie/packages).

Consumers need a `<server id="github-ossie">` entry in their
`~/.m2/settings.xml` with a GitHub PAT (scope `read:packages`) to
resolve snapshots. See `github-*` entries in
[spiculedata/saiku's root pom](https://github.com/spiculedata/saiku/blob/development/pom.xml)
for the pattern.

## Releases (Maven Central)

Release publication runs through
`.github/workflows/release.yml` on GitHub Release published. The
workflow uses `-P release` (in `pom.xml`) which:

- Signs artifacts with GPG (needs `GPG_PRIVATE_KEY` +
  `GPG_PASSPHRASE` secrets)
- Deploys via the Sonatype Central Publishing plugin to
  [central.sonatype.com](https://central.sonatype.com/)
  (`central` server id, `CENTRAL_USERNAME` + `CENTRAL_TOKEN` secrets)

### One-time Sonatype setup

Before the first release will succeed, the `bi.saiku.ossie` groupId
must be verified on Central Portal:

1. Log in to https://central.sonatype.com/ with the org account
2. Namespace → add `bi.saiku.ossie`
3. Verify DNS ownership of `saiku.bi` by adding a TXT record on
   `saiku.bi.` matching the value Central shows (typical value:
   the Central verification key)
4. After DNS propagation (usually < 5 min), click Verify. Central
   marks the namespace ready.

### One-time secrets

Add to the repo's Actions secrets (Settings → Secrets → Actions):

- `CENTRAL_USERNAME` — user token username from
  central.sonatype.com → Setup → Generate User Token
- `CENTRAL_TOKEN` — the paired token password
- `GPG_PRIVATE_KEY` — the `-----BEGIN PGP PRIVATE KEY BLOCK-----`
  export of the release-signing key. Generate with `gpg --gen-key`
  then export via `gpg --export-secret-keys -a KEY_ID`
- `GPG_PASSPHRASE` — the passphrase for that private key

Publish the public half of the key to a keyserver so consumers can
verify signatures:

    gpg --keyserver keys.openpgp.org --send-keys KEY_ID

### Cutting a release

1. Bump `<version>0.1.0-SNAPSHOT</version>` → `<version>0.1.0</version>`
   in `pom.xml`
2. Commit + tag `v0.1.0` + push
3. Create a GitHub Release from that tag (triggers the workflow)
4. When the workflow finishes, verify at
   [central.sonatype.com](https://central.sonatype.com/artifact/bi.saiku.ossie/ossie-core)
5. Bump `pom.xml` back to the next SNAPSHOT (`0.2.0-SNAPSHOT` etc.),
   commit, push

`autoPublish` is deliberately `false` in the release profile — that
gives you a chance to inspect the staged bundle in Central Portal and
click Publish manually. Flip to `true` in `pom.xml` once you're
confident nothing needs a last look.

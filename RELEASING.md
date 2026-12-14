# Maven release procedure

Use JDK 21, the Maven wrapper, Bash, unzip, Git and shasum. Keep the
`revision` values in the root and `dubbo-dependencies-bom/pom.xml` aligned.
Follow the [Dubbo release guide](https://dubbo.apache.org/en/contact/committer/release-guide/common/).

## Rehearsal

Run `bash release.sh candidate` or the [Maven release rehearsal](.github/workflows/release.yml).
This runs the release reactor against a temporary file repository. It skips
signing, tests and Spotless. Run the separate Release Test workflow before
starting a vote. No credentials are needed for this rehearsal. Look under
`target/release-candidate/` for the two unsigned ZIPs, SHA-512 sidecars and
`maven-coordinates.txt`, the inventory of POMs, BOMs, JARs and plugins actually
deployed by Maven. The temporary repository is removed on exit.

The reactor includes the parent, the dependency and consumer BOMs, the
`dubbo` and `dubbo-all-shaded` distributions, split runtime modules, starters
and `dubbo-maven-plugin`. The assembly module produces source and demo binary
ZIPs. Test, demo, core SPI aggregation and assembly modules are excluded from
Maven distribution. The xDS probe image belongs to the Admin release.

## Signed staging and publication

1. Commit a non-snapshot version and create a reviewed tag matching the
   revision, for example `3.3.7` or `dubbo-3.3.6`. Use a clean checkout.
2. Configure the server ID `apache.releases.https` in your local Maven
   settings for [ASF Nexus staging](https://infra.apache.org/publishing-maven-artifacts.html).
   Use an ASF account authorized for `org.apache.dubbo`. Make the signing key
   in the Dubbo KEYS file available to your local GPG agent.
3. Run `SIGNING_KEY=<fingerprint> bash release.sh stage <exact-tag>` with
   the placeholders replaced. This **writes to Apache Nexus**. Keep
   credentials and private keys off CI. Inspect the generated ZIP files,
   verify the signatures and close the staging repository without releasing it.
4. Upload the signed source and binary ZIPs and their SHA-512 files from
   this signed run to the Dubbo development distribution area. Include
   the tag, commit, staged artifacts and checksums in the PMC vote.
5. On approval, promote those exact files into the ASF release area and
   release the closed Nexus staging repository for Maven Central sync.
   On rejection, drop the staging repository and prepare a fresh candidate.
   Never distribute the unsigned workflow rehearsal as the voted release.

# Preparing InspectSQL 0.1.0

The Central bundle contains `io.github.icher-g:inspectsql-parent:0.1.0` as a POM and the `inspectsql-core` and `inspectsql-jdbc` libraries with their POMs, binary JARs, source JARs, and Javadoc JARs. Consumers need the parent POM to resolve inherited dependency versions. The simulator, integration-test module, and benchmarks are local reactor modules.

## Verify the release

Use JDK 21 and Docker from the release checkout.

```sh
mvn -B -ntp -Ppostgresql-it clean verify
```

Check `inspectsql-it/target/failsafe-reports/failsafe-summary.xml` for four completed PostgreSQL tests and zero skips, errors, and failures. The parent POM pins the archive timestamp for reproducible builds with the same JDK and Maven versions. [Release gates](first-release-design.md#release-gates)

## Assemble the Central bundle locally

Use a GPG key registered for the Central publisher and available to your local GPG agent. If prompted, unlock the key in the GPG desktop dialog. The profile creates a signed bundle and checksums on disk.

```sh
mvn -ntp -Pcentral-release -pl '.,inspectsql-core,inspectsql-jdbc' clean deploy
jar tf target/central-publishing/central-bundle.zip
```

Inspect the bundle for exactly three artifact directories under `io/github/icher-g`. Each POM and JAR should have a detached signature. Use the project release signing key for the bundle you intend to upload. [Central requirements](https://central.sonatype.org/publish/requirements/) · [Central local bundle configuration](https://central.sonatype.org/publish/publish-portal-maven/#skipupload)

## Publish after approval

1. Tag the verified commit `v0.1.0`.
2. Upload the signed bundle through the Central Portal. Check validation and approve publication in the portal.
3. After `io.github.icher-g:inspectsql-jdbc:0.1.0` resolves from Maven Central, create the GitHub Release for `v0.1.0` using [the release notes](release-0.1.0.md). Use GitHub's generated source archives and link to Maven Central for the runtime libraries.

Track the completed release in [ISQL-11](https://github.com/icher-g/inspect-sql/issues/11).

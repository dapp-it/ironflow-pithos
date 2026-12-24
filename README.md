# ironflow-pithos

[![tests](https://github.com/dapp-it/ironflow-pithos/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/dapp-it/ironflow-pithos/actions/workflows/ci.yml)
[![scans](https://github.com/dapp-it/ironflow-pithos/actions/workflows/scans.yml/badge.svg?branch=main)](https://github.com/dapp-it/ironflow-pithos/actions/workflows/scans.yml)
<!-- With codeql.yml in the repository, once code scanning is available to it:
[![codeql](https://github.com/dapp-it/ironflow-pithos/actions/workflows/codeql.yml/badge.svg?branch=main)](https://github.com/dapp-it/ironflow-pithos/actions/workflows/codeql.yml)
-->

A test kit for the Testcontainers containers of Iron-Flow's modules: the one place a test says how a container runs.
Every container runs as its image's measured non-root user and group, with no capability, no privilege gain and no
Ryuk, the reaper that holds the container engine's socket. A database's data folders are a bounded tmpfs. An image the
kit has not measured is refused, never given a guessed user. Taken in test scope; Testcontainers is the consumer's.
The kit also holds a heap meter for tests, and a check that an image build runs on the program it packed.

**Who it is for:** Java developers who test with Testcontainers and want their test containers to run without root, without
capabilities and without Ryuk.

## An example

Start a PostgreSQL for a test. `HardenedContainers` is in `de.dappit.iron.testkit.containers`:

```java
try (PostgreSQLContainer db = HardenedContainers.nonRoot(new PostgreSQLContainer("postgres:18.6"))) {
    db.start();
    user = db.execInContainer("id", "-u").getStdout().strip();
}
```

`user` is `999`, the image's own user, and not root. The kit takes `postgres:18.6` because it has measured that image; for an image it
does not know, name the user yourself: `HardenedContainers.nonRoot(container, "1000:1000")`.

## How to add it

**Your own program must run on Java 25** or later. The library's classes are built for it, and an older Java refuses to load them.

```xml
<dependency>
    <groupId>de.dappit</groupId>
    <artifactId>iron-common-container-testkit</artifactId>
    <version>2.1.0</version>
    <scope>test</scope>
</dependency>
```

No registry holds it. You build it from its signed tag, `v<version>`, and install it into your local Maven repository. As long
as the tag is not here, that version is not released. Clone [ironflow-omphalos](https://github.com/dapp-it/ironflow-omphalos)
beside this repository, at its signed tag for the version that `<parent>` names in [pom.xml](pom.xml).
Then, in the folder of this repository, with JDK 25 and Maven 3.10.0 or later:

```bash
(cd ../ironflow-omphalos && mvn -B -ntp install)
mvn -B -ntp install -DskipTests
```

The last command leaves this library's own tests out, because some of them start containers.

Your build brings Testcontainers 2 itself. It must also set the environment variable `TESTCONTAINERS_RYUK_DISABLED=true` for the
JVM of your tests, for example in the `environmentVariables` of Maven's surefire plugin: without it the kit refuses to start a
container.

The missing-class check is no test and needs no dependency: run it with JDK 25 on the Spring Boot jar your build packed. Name the
package of your own code, here `com.example.shop`, and after it your own lists of classes that may be missing, if you have any:

```bash
java -cp ~/.m2/repository/de/dappit/iron-common-container-testkit/2.1.0/iron-common-container-testkit-2.1.0.jar \
  de.dappit.iron.testkit.program.MissingClasses target/shop.jar com.example.shop
```

It exits with 0 when nothing is missing without a reason, with 1 when something is or when the jar holds no class of that package, and
with 2 and one line of usage when the jar or the package is not named.

## What it is

- **The hardening**, `de.dappit.iron.testkit.containers.HardenedContainers`:
  - `nonRoot(container)` runs the container as its image's user from `image-users.txt`, and `nonRoot(container, user)`
    as a non-root `uid:gid` the caller names. Group 0 and uid 0 are refused.
  - Both set `no-new-privileges` and `cap_drop: [ALL]`, clear the capabilities an image's own container class adds
    (Vault's `IPC_LOCK`), and use no privileged mode. A seccomp, AppArmor or SELinux profile your test names stays.
  - Your test may go on changing the container: its entrypoint, name, ports, a read-only root. The create command is judged
    last, as the engine will get it. One that ends up with root or group 0, a capability, privileged mode, without
    `no-new-privileges`, with a profile switched off, with a pid, ipc, user, uts or cgroup namespace or a device of the host,
    or with a mount that reaches the engine's socket is refused, names what was weakened, and the container is never created.
    Change single settings on `cmd.getHostConfig()`; a new host config in its place drops the hardening and is refused.
  - What it does not judge: the contents of a profile your test names, and the host's network.
    It catches a slip, not a test that wants around it: a volume taken from another container, or the options of a volume
    driver, are not followed.
  - Ryuk never runs. The kit refuses to harden a container in a test JVM without `TESTCONTAINERS_RYUK_DISABLED=true`,
    read as Testcontainers reads it, which the open parent's surefire sets. A JVM shutdown hook stops the containers it hardened instead. Each container
    carries the label `ironflow.test-run` with the run's id, so a runner can remove what a killed JVM left.
  - A test JVM that the build says may not reach the engine is refused at once, with the reason, instead of hanging.
  - The data folders of a database or broker, from `image-data.txt`, are mounted as a bounded tmpfs owned by the
    container's user. `dataOnDisk(container, reason)` keeps them on disk, with the reason as a label.
- **The measured users and data folders**, `ImageUsers` and `ImageData`, read from `image-users.txt` and
  `image-data.txt`. Each line was measured on the image. A new test image is measured there first. Where the line depends on
  the tag, as for `postgres` and `redis`, an image named by its digest alone is refused: name `repository:tag@sha256:...`.
- **No Ryuk from the first call**, `RefuseRyuk`: Testcontainers asks it for the name of every image, Ryuk's included,
  before anything starts. It is found through `META-INF/services`, so a consumer sets nothing. If your build names an
  image substitutor of its own (`TESTCONTAINERS_IMAGE_SUBSTITUTOR`), Testcontainers asks that one instead: let it call
  `new RefuseRyuk().apply(image)` first. `nonRoot` refuses in a JVM whose substitutor lets Ryuk pass. What remains: in such a
  JVM, without the environment variable, a `Network.newNetwork()` before the first `nonRoot` starts Ryuk.
- **Measured waits**, `StartupWaits`: how long a MySQL container's first start is waited for, with its measurement.
- **The non-root StarRocks image**, `StarRocksImage.ensure()`: runs the consumer's image script with `--ensure` and
  returns the image it prints. The consumer's build names the script in the system property
  `iron.testkit.starrocks-image.script`. The script gets an empty stdin and 20 minutes.
- **The heap meter**, `de.dappit.iron.testkit.heap.HeapMeter`: the heap one call keeps and the most it used while it ran,
  measured in the JVM that runs it.
- **The missing-class check**, `de.dappit.iron.testkit.program.MissingClasses`: reads a Spring Boot jar and names each
  class the program's own code reaches that neither the jar nor the JDK carries, with the way that leads to it.
  - The program's own code is the package you name. The check starts at every method of it and follows each call, as it is
    written, through the libraries in the jar.
  - It reads what the JVM resolves when that code runs: calls and fields, lambdas and method references with their types,
    class constants, casts, arrays, caught exceptions, static initialisers, the components of a record whose own
    `toString`, `equals` or `hashCode` is reached, and what each class on the way extends and implements.
  - It does not read a class name built at run time (`Class.forName`), a configuration file, an annotation, the type of a
    parameter or a field, and it does not guess which class answers a call on an interface. A class reached only that way
    is not named.
  - It reads a jar as the JVM does: by its central directory, and a multi-release jar by the version of each class that the
    JDK running the check would load. A class that unpacks to more than 16 MiB, a packed jar of more than 1 GiB, or classes
    that fill more than half of the check's heap are refused by name.
  - A class meant to be missing stands in `missing-classes.txt` with the class that asks for it and the reason; your own
    list, in the same form, follows the package on the command line.
- **Its tests**, under `src/test/java`. Most run without a container engine. `HardenedContainersLiveTest` starts
  every measured image but `caddy` and `iron-flow-starrocks` through the kit and needs one; so do one case of
  `StartupWaitsTest` and the example above, in `ReadmeExampleTest`. With them run the guards of
  [ironflow-omphalos](https://github.com/dapp-it/ironflow-omphalos): one licence, open poms, the file registry, and
  human dignity first.

The artifact is `de.dappit:iron-common-container-testkit`. The Java package is `de.dappit.iron.testkit`.

## What it is not

- Not a container runtime and not a Testcontainers fork: Testcontainers, the engine and the images come from the
  consumer, and the kit only says how a container runs.
- Not a sandbox: a hardened container still runs on the consumer's engine, with that engine's rights.
- No image is shipped or pulled by the kit itself: Testcontainers pulls what a test asks for, from where the consumer's
  engine reads.
- Not a reaper: without Ryuk, a container a killed JVM left behind is removed by the runner, by its label.
- Not a copy of Iron-Flow's history: this repository starts from one snapshot of its files.
- No secret, key or credential is kept here, and no workflow publishes to a public transparency log.
- Nothing in this repository is called secure, certified or compliant.

## Build and test

You need JDK 25 (the workflows use Eclipse Temurin) and Maven 3.10.0 or later, which the open parent requires.

```bash
(cd ../ironflow-omphalos && mvn -B -ntp install)
mvn -B -ntp verify
```

`HardenedContainersLiveTest`, one case of `StartupWaitsTest` and one of `ReadmeExampleTest` start containers: they need a container engine the build
can reach, and Testcontainers pulls the measured images from their public registries. Without an engine they fail; they
are never skipped.

The library builds on the open parent `de.dappit:iron-open-parent` 2.1.1 of ironflow-omphalos. Its pom names no
registry for the parent, so Maven reads it from your local repository: the first command installs it there, from a
clone of ironflow-omphalos beside this one.

On GitHub, the `tests` workflow runs the same through the reusable workflow of ironflow-omphalos, named by one commit of
it, which first builds the open parent and the guards from that same commit, so no registry is asked for them. A run
that executed fewer tests than the floor in `.github/workflows/ci.yml` is red, even when Maven
reports success. Human dignity's scan runs in the same workflow, from omphalos too. Every action a workflow uses is
pinned to one commit, and the workflow token can only read. CodeQL comes in when code scanning is available to this
repository.

No workflow publishes the library yet: the pom names no `distributionManagement` until a release job exists.

Releases follow semantic versioning. A version is released when its signed tag `v<version>` is in this repository.
[CHANGELOG.md](CHANGELOG.md) says what each one brings.

## Licence

Apache License 2.0. The full text is in [LICENSE](LICENSE) and the notices are in [NOTICE](NOTICE).

## Reporting a vulnerability

Please do not open a public issue for a security problem. Report it privately through GitHub's private vulnerability
reporting, as [SECURITY.md](SECURITY.md) describes.

## Contributing

Changes reach the default branch only through a pull request with an approving review and green required checks (a code
owner's review once the maintainers' team is named); nobody force-pushes it or deletes it. Release tags are signed.

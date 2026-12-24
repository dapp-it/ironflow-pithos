# Security policy

## Reporting a vulnerability

Please do not report a security problem in a public issue, discussion or pull request: those are visible to everyone
before a fix exists.

Report it through GitHub's private vulnerability reporting instead: on this repository's page, open the
**Security and quality** tab (on some pages it is called **Security**) and choose **Report a vulnerability**. Only you
and the maintainers of this repository see the report. When a fix ships, the report can become a published security
advisory. GitHub describes the steps in
[Privately reporting a security vulnerability](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing-information-about-vulnerabilities/privately-reporting-a-security-vulnerability).

## What helps us

- what an attacker gains, and under which conditions;
- the smallest steps that show it;
- the commit or release you tested;
- whether the problem is already known anywhere in public.

## Scope

This repository: a container the kit hardens that runs as root, in group 0, with a capability, with a privilege
gain, in privileged mode, in a namespace of the host that the kit says it refuses, with a device of the host or with the
engine's socket, also when a later modifier of the test asks for it; a test JVM in which the kit lets Ryuk, which holds the engine's socket, start; an
image the kit runs under a guessed user instead of refusing it; a data folder it mounts that is not bounded or not
owned by the container's user; a file of the consumer's the kit runs or reads other than the one the consumer's build
names; and a workflow, scanner or hook of this repository that runs more, or with more rights, than it says. A problem in
another Iron-Flow repository is reported in that repository. A problem in a third-party library goes to that
library's maintainers; tell us as well if an Iron-Flow repository is affected.

## Supported versions

Only the latest release receives security fixes. A version is released when its signed tag `v<version>` is in this
repository.

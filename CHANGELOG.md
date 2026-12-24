# Changelog

What each version brings, newest first. A version is released when its signed tag `v<version>` is in this repository.

## 2.1.0

The first release, `de.dappit:iron-common-container-testkit`:

- Testcontainers containers that run as their image's measured non-root user, with no capability and without Ryuk; the
  final create command is judged, and a weaker one is refused before the container exists;
- the measured users, data folders and first-start waits of the images it knows; an image it has not measured is refused;
- a heap meter for tests;
- a check that names each class a packed program's own code reaches and the program does not carry: you name the package of that code.

The tests that start containers need a container engine, and the floor of tests counts them. Nothing in it is certified.

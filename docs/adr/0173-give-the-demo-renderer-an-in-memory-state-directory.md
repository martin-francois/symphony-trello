---
status: accepted
date: 2026-12-26
decision-makers: [François Martin]
consulted:
  - "[GitHub issue #1275](https://github.com/martin-francois/symphony-trello/issues/1275)"
  - "[ADR 0074](0074-hyperframes-readme-demo-video.md)"
  - "[ADR 0149](0149-check-hyperframes-updates-by-rendering-in-ci.md)"
  - "[Docker: tmpfs mounts](https://docs.docker.com/engine/storage/tmpfs/)"
informed: [Future maintainers, Contributors]
---

# Give the demo renderer an in-memory state directory

## Context and Problem Statement

`scripts/render-readme-demo.ts` renders the README demo with `hyperframes render --docker`. The
HyperFrames CLI starts a container, mounts the project read-only at `/project`, and runs itself
again inside the container. After a finished render, HyperFrames records it in
`<project>/.hyperframes/video-state.json`. Inside the container that directory is on the read-only
mount, so every successful render ends with:

```text
[hyperframes] Post-render step 'recordRenderSuccess' failed (render already succeeded): EROFS: read-only file system, open '/project/.hyperframes/video-state-lock/owner.pid-...tmp'
```

HyperFrames has no option for this, neither in the pinned version nor in 0.10.75, the newest release
on the date of this decision. The state path is fixed below the project, a symbolic link that leaves the
project is refused, no option or environment variable turns the record off, and the arguments of
`docker run` are fixed in the CLI.

How does the renderer record a finished render without an error, while the container still cannot
write to the project?

## Decision Drivers

* A successful render MUST NOT log a file system error.
* The container MUST NOT be able to write to the project inputs.
* The warning MUST NOT only be filtered from the output, because a filter could also hide a real
  failure.
* HyperFrames MUST keep control of its image and its other container arguments, so that a Renovate
  update needs no copied argument list.
* A HyperFrames release that changes its mounts MUST be noticed.

## Considered Options

* A `docker` wrapper on `PATH` that adds an in-memory mount for the state directory.
* Start the renderer container from a repository script.
* Replace the cached renderer image with one that declares a volume.
* Mount the project writable.
* Filter the warning, or accept it.

## Decision Outcome

Chosen option: "A `docker` wrapper on `PATH` that adds an in-memory mount for the state directory",
because it adds one supported Docker option and leaves everything else to HyperFrames.

`runHyperframes` in `scripts/readme-demo-hyperframes.ts` puts `scripts/readme-demo-docker` first on
`PATH` for the HyperFrames CLI, so the CLI finds the wrapper `scripts/readme-demo-docker/docker`. For
`docker run` the wrapper adds `--tmpfs /project/.hyperframes`. It passes every other command to the
real `docker` unchanged. The project mount stays read-only. Only the state directory above it is
writable, and it exists in memory until the container ends. The wrapper creates the empty mount point
in the project first, because the container engine cannot create it below a read-only mount.

The lost record does not affect repeated renders. HyperFrames uses it to show the latest render in its
Studio and to clean up old check reports and snapshots. Each render here uses a new container and a
new temporary copy of the project. The CLI outside the container also records the render in that
copy, and the script deletes the copy at the end.

### Consequences

* Good, because a successful render ends without the error, and a new error stays visible.
* Good, because the project mount stays read-only.
* Good, because the wrapper refuses to start a container without the read-only project mount, so the
  `readme-demo-render` check fails when HyperFrames changes that mount.
* Bad, because the wrapper depends on the mount that HyperFrames uses, which is not a documented
  interface.
* Bad, because on native Windows the CLI only finds `docker.exe`. The wrapper is not used there, and
  the harmless warning stays.

### Confirmation

`scripts/readme-demo-docker.test.ts` runs the CLI wrapper with a fake HyperFrames and a fake
container engine. It requires the in-memory mount next to the unchanged read-only project mount,
other `docker` commands to pass through unchanged, and a container without the read-only project mount
to be refused.

On 2026-12-26 a one-second composition was rendered twice with the pinned HyperFrames version and the
same image, through Podman's `docker` command. Without the wrapper the render logged the `EROFS`
error. With it the render did not, and both MP4 files were identical byte for byte. In a container
started through the wrapper, writes to project files failed with a read-only error, and a write to
the state directory succeeded without reaching the project directory on the host.

## Pros and Cons of the Options

### A `docker` wrapper on `PATH` that adds an in-memory mount for the state directory

HyperFrames starts `docker` by name. A small Bash script with that name comes first on `PATH`, adds
one mount to `docker run`, and then runs the real command.

* Good, because HyperFrames still builds the image and chooses all other arguments.
* Good, because Docker and Podman both support `--tmpfs` below a read-only bind mount.
* Bad, because a reader has to know that a wrapper is in between. The render script's environment and
  the wrapper's header say so.

### Start the renderer container from a repository script

The repository would run the HyperFrames image itself, with its own mounts and arguments.

* Good, because every argument would be visible in the repository.
* Bad, because HyperFrames has no command that only builds the image, so the repository would also
  copy the build step.
* Bad, because each HyperFrames update could change arguments that the repository copy then misses.

### Replace the cached renderer image with one that declares a volume

HyperFrames uses an existing image when its tag matches. The repository would build an image with
`VOLUME /project/.hyperframes` and give it that tag.

* Good, because it also works on native Windows.
* Bad, because it changes the image for every other HyperFrames project on the same computer.

### Mount the project writable

The wrapper would remove `:ro` from the project mount. The project is already a temporary copy.

* Good, because HyperFrames would keep its record in the usual place.
* Bad, because the renderer could change the inputs during a render, and nothing would notice.

### Filter the warning, or accept it

The render script would drop the line from the output, or leave it.

* Good, because it needs little or no code.
* Bad, because the failure stays. An error in every successful render also teaches readers to ignore
  errors.

## More Information

Remove the wrapper when HyperFrames gives its container a writable state directory or an option to
turn the record off. If HyperFrames mounts the same path itself, the container engine rejects the
duplicate mount and the render fails, which shows that the wrapper is no longer needed.

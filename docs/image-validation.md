# Worker image validation

The image uses the existing Paketo Java build with Java 25 and the locked FFmpeg buildpack.
The generated Spring Boot process is the default command. No server process or separate launch
wrapper is included. The image runs as a non-root user.

Build and validate a local image with Java 25, the Node version in
`buildpacks/ffmpeg/.nvmrc`, Docker, and `pack`:

```sh
./mvnw verify
.github/actions/pack-build/build-worker-image.sh streamarr-worker:local
./mvnw verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false \
  -Dit.test=WorkerImageIT -Dfailsafe.excludedGroups=SmokeTest \
  -Dworker.image=streamarr-worker:local -Djacoco.skip=true
```

The build validates FFmpeg notices and checksums, preserves the license and source materials,
and checks, inside the resulting image, that FFmpeg writes H.264/AAC fragmented MP4 to its
standard output and encodes AV1. OCI labels record the
source commit. The OCI version label defaults to the Maven project version. An optional second argument to
`build-worker-image.sh` supplies the release version. The `org.streamarr.contract.version` label records the pinned Buf SDK version.
Validation checks these labels against the expected values. These commands do not publish the image.

`WorkerImageIT` starts the actual Boot image beside a scripted control plane in the same network
namespace. It leaves the worker endpoint unset to exercise `127.0.0.1:9090`. It verifies:

- Readiness is down before the control plane accepts registration and up afterward. Liveness is up.
- Without a GPU, registration advertises libx264, libx265 and libsvtav1 as software encoders.
- The image probes a real media file mounted read-only.
- Remuxing and transcoding upload segments that decode successfully and have the expected dimensions.
- A mounted executable can inject a typed transcode failure without making the worker unready.
- Container termination sends the media process its graceful quit command and closes the session.
- Stopping a job whose segment upload awaits acknowledgement lets FFmpeg flush and exit on its own,
  without a forced kill, before the worker reports the stop.

The existing JVM smoke tests remain separate. The image tests carry the `ImageTest` tag and are
excluded from ordinary Maven runs. CI runs them explicitly against native amd64 and arm64 images.
The aggregate `build` check includes both image jobs.

After human review and merge, a push to `main` publishes each tested native image to Docker Hub
`streamarr/streamarr-transcode-worker`. The publishing steps reuse the tested image without rebuilding.
Pull request CI and manual CI runs do not authenticate or publish; see [preview images](#preview-images)
for the one opt-in exception. The workflow uses the existing
`DOCKERHUB_USERNAME` and `DOCKERHUB_TOKEN` organization secrets and a read-only GitHub token.

Each native job records its registry digest. After both jobs pass, the shared publication workflow
combines those exact digests into a multi-architecture index. The `published-image-<source SHA>`
artifact contains `image.json`, the registry index and metadata, and both native receipts.
`image.json` records the immutable image reference, source commit, Maven version, and native digests.
The Buf SDK version remains in the image's `org.streamarr.contract.version` label. Tags have the form
`sha-<full source SHA>` and `sha-<full source SHA>-<architecture>`. When the Maven version is
`X.Y.Z-SNAPSHOT`, the current `main` build also publishes that exact snapshot tag from the same
verified native digests. Publication is serialized, and stale reruns leave the snapshot tag unchanged.
Stable version tags remain owned by Release Publisher. Consumers pin a tag and digest, such as
`streamarr/streamarr-transcode-worker:0.1.0-SNAPSHOT@sha256:...`, because tags can be replaced.

Local publication tests use a registry fake to verify that native publication promotes the tested
image. Tests in `streamarr/streamarr-workflows` cover receipt validation, multi-architecture publication,
and tag promotion. These tests never authenticate or contact a registry.

Published GitHub releases also trigger Release Publisher, which rebuilds the tagged revision on
both native runners. It runs the same media checks and `WorkerImageIT` command before Docker Hub
authentication, then publishes native commit tags and a multi-architecture version tag.
Only GitHub's latest release updates `latest`. See [releases](releases.md) for validation and retry behavior.

## Preview images

To publish a preview image of a pull request, post a new comment that contains only
`/deploy-preview`. The command is case-sensitive. The commenter must be an owner, member or
collaborator with write access or higher. The pull request must be open, and its branch must be in
this repository. Pull requests from forks get no preview.

The preview is a linux/amd64 image with the tag
`streamarr/streamarr-transcode-worker:pr-<number>`. The server uses the same command and tag form,
so a server preview and a worker preview can run together on one test host.

The [Preview Image workflow](../.github/workflows/preview.yml) runs three jobs:

1. **Authorize.** The [shared authorization workflow](https://github.com/streamarr/streamarr-workflows#readme)
   checks the command, the commenter's access and the pull request. It returns the full SHA of the
   pull request's head commit. No other job starts without that SHA.
2. **Build.** This job checks out exactly that commit. It has a read-only token, no secrets, no saved
   Git credentials and no Actions cache, and it stops after 30 minutes. It builds the image with the
   [`pack-build` action](../.github/actions/pack-build/action.yml), so the preview passes the same
   media runtime checks as CI. It does not run `WorkerImageIT`, which the pull request's own CI runs.
   It uploads `preview-image.tar` in the `preview-image` artifact only when the image is for
   linux/amd64 and its revision label is the authorized commit.
3. **Publish.** The shared publisher never checks out or runs the pull request's code. It authorizes
   the request again and accepts only the image that the same run attempt built. The pull request
   must still be open at the built commit. The publisher then pushes the preview tag and comments
   with the commit and the pull command.

Know these limits before you request a preview:

- The build runs the pull request's code in the default branch's workflow context. Request a preview
  only for changes that you trust.
- The build takes its actions and image scripts from `main`, not from the pull request. A preview
  leaves out the pull request's changes to `.github/actions`, but includes its changes to the worker
  and to the FFmpeg buildpack.
- A push during the build stops the publication. Post the command again.
- To retry a failed run, rerun all of its jobs. The publisher refuses an image from an earlier attempt.
- GitHub runs comment-triggered workflows from `main`, so a change to these workflows takes effect
  only after it merges.

Closing or merging the pull request starts
[Preview Image Cleanup](../.github/workflows/preview-cleanup.yml), which removes the pull request's
preview tag. The job waits for a publication that is already in progress. It looks up the tag before
it deletes the tag:

- When Docker Hub answers that the tag does not exist (HTTP 404), the job succeeds and deletes
  nothing. A pull request without a preview ends this way. This result does not show that the token
  can delete tags.
- When the lookup fails with any other answer, the job fails and does not try to delete the tag.
- When the tag exists, the job deletes it. If Docker Hub refuses the deletion with HTTP 403, the job
  fails and the tag stays on Docker Hub. Docker Hub has refused preview tag deletions in
  `streamarr-server` this way. The cause of those refusals is not known.

To delete an existing tag, the `DOCKERHUB_TOKEN` secret must hold the personal access token of a
Docker Hub user. The user needs access to `streamarr/streamarr-transcode-worker`, and the token needs
delete permission. An organization access token cannot delete the tag. Cleanup uses Docker Hub's
`/v2/repositories/` paths, and Docker Hub
[accepts organization access tokens only on `/v2/namespaces/` paths](https://docs.docker.com/reference/api/hub/latest/).
After a failed cleanup, check the token's access and permission, then rerun the job.

Hardware encoder support and redistribution materials remain in the moved buildpack. Ordinary
CI runners prove CPU operation. They do not claim to exercise GPU devices or drivers.

Before server cutover, worker issue #4 also requires an immutable published digest and the real
Istio checks using that image. The server's scripted mesh test alone does not prove the final
worker image. Server issue #352 owns consumer migration and source removal after that validation.

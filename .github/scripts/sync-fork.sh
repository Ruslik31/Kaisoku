#!/usr/bin/env bash
set -euo pipefail

dry_run=${1:-true}
upstream=${2:-https://github.com/glitch-228/Kaisoku.git}
test "$dry_run" = true || test "$dry_run" = false

git config user.name 'github-actions[bot]'
git config user.email '41898282+github-actions[bot]@users.noreply.github.com'
git fetch --no-tags origin refs/heads/unstable:refs/remotes/origin/unstable refs/heads/unstable-ci:refs/remotes/origin/unstable-ci
git fetch --no-tags "$upstream" refs/heads/unstable
upstream_sha=$(git rev-parse FETCH_HEAD)
git switch -c sync-clean origin/unstable
if ! git merge --no-edit "$upstream_sha"; then
  echo '::error::Upstream conflicts with unstable. Neither branch was changed.'
  exit 1
fi
for path in .github/workflows/build.yml .github/workflows/release.yml .github/workflows/sync-fork.yml .github/workflows/signing-candidate.yml .github/scripts/sync-fork.sh; do
  if git cat-file -e "HEAD:$path" 2>/dev/null; then
    echo "::error::Clean unstable unexpectedly contains $path; refusing to publish."
    exit 1
  fi
done
git switch -c sync-ci origin/unstable-ci
if ! git merge --no-edit sync-clean; then
  echo '::error::Clean unstable conflicts with unstable-ci. Neither branch was changed.'
  exit 1
fi
if ! git diff --quiet sync-clean sync-ci -- . ':(exclude).github/workflows/build.yml' ':(exclude).github/workflows/release.yml' ':(exclude).github/workflows/sync-fork.yml' ':(exclude).github/workflows/signing-candidate.yml' ':(exclude).github/scripts/sync-fork.sh'; then
  echo '::error::The CI branch differs from unstable beyond the approved CI files.'
  exit 1
fi
if [[ "$dry_run" == false ]]; then
  git push --atomic origin sync-clean:refs/heads/unstable sync-ci:refs/heads/unstable-ci
fi
printf 'Upstream: %s\nBuild source: %s\nCI branch: %s\n' "$upstream_sha" "$(git rev-parse sync-clean)" "$(git rev-parse sync-ci)"

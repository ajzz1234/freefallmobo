#!/usr/bin/env bash
# Publish the Android APK as a GitHub Release on the fork.
#
#   clients/android/scripts/publish-release.sh            # create (or update) the release
#   DRY_RUN=1 clients/android/scripts/publish-release.sh  # check everything, change nothing
#
# Needs: git, the GitHub CLI (gh) logged in with write access to the repo
# (gh auth login), and sha256sum or shasum. Run from anywhere inside the clone.
set -euo pipefail

REPO="ajzz1234/freefallmobo"
BRANCH="claude/android-port-1797574363"
VERSION="0.3.8"
TAG="android-v${VERSION}"
APK="clients/android/release/Freefall-android-${VERSION}.apk"
SHA256="d968dbb5eafbae0b8a4e8ed0480b05fcc759d016af34b1b393ffa0f00034598a"
DRY_RUN="${DRY_RUN:-0}"

say() { printf '==> %s\n' "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
run() { if [ "$DRY_RUN" = 1 ]; then printf 'DRY RUN, would run:'; printf ' %q' "$@"; printf '\n'; else "$@"; fi; }

command -v git >/dev/null || die "git is not installed"
command -v gh >/dev/null || die "the GitHub CLI (gh) is not installed: https://cli.github.com"

root="$(git rev-parse --show-toplevel 2>/dev/null)" || die "run this inside a clone of $REPO"
cd "$root"

say "Fetching $BRANCH"
git fetch origin "$BRANCH" # works in single-branch and shallow clones too: the result is FETCH_HEAD
fetched="$(git rev-parse FETCH_HEAD)"
current="$(git branch --show-current)"
if [ "$current" != "$BRANCH" ]; then
    [ -z "$(git status --porcelain --untracked-files=no)" ] || die "uncommitted changes on ${current:-a detached HEAD}: commit or stash them first"
    if git show-ref --verify --quiet "refs/heads/$BRANCH"; then git checkout "$BRANCH"; else git checkout -b "$BRANCH" "$fetched"; fi
fi
git merge --ff-only "$fetched" || die "local $BRANCH has commits that are not on GitHub: push or drop them first"

[ -f "$APK" ] || die "$APK is missing on $BRANCH"
if command -v sha256sum >/dev/null; then got="$(sha256sum "$APK" | cut -d' ' -f1)"; else got="$(shasum -a 256 "$APK" | cut -d' ' -f1)"; fi
[ "$got" = "$SHA256" ] || die "checksum mismatch for $APK: expected $SHA256, got $got (wrong or corrupted file; do not publish it)"
say "APK checksum OK ($SHA256)"

gh auth status >/dev/null 2>&1 || die "gh is not logged in: run 'gh auth login' first"
perm="$(gh api "repos/$REPO" --jq .permissions.push 2>/dev/null || true)"
[ "$perm" = "true" ] || die "this gh login cannot write to $REPO (push permission: ${perm:-unknown})"

commit="$(git rev-parse HEAD)"
notes="$(mktemp)"
trap 'rm -f "$notes"' EXIT
cat > "$notes" <<EOF
Freefall for Android ${VERSION}: the fork's latest brain (any model: OpenRouter, OpenAI, Anthropic, Gemini, DeepSeek, Vercel, or your own OpenAI-compatible server) running inside the app.

Install: download Freefall-android-${VERSION}.apk on the phone, allow installs from this source, open it. Then Settings > Accessibility > Freefall: on. In the app: pick a model and key, choose Phone mode, tap Start.

Built from \`${BRANCH}\` at ${commit}.
SHA-256: \`${SHA256}\`

Not yet tested on a real device by the build. Report problems with the text of the app's Diagnostics tab.
EOF

if gh release view "$TAG" --repo "$REPO" >/dev/null 2>&1; then
    say "Release $TAG exists: replacing its APK"
    run gh release upload "$TAG" "$APK" --repo "$REPO" --clobber
else
    say "Creating release $TAG"
    run gh release create "$TAG" "$APK" --repo "$REPO" --target "$commit" \
        --title "Freefall for Android ${VERSION}" --notes-file "$notes" --prerelease
fi

if [ "$DRY_RUN" = 1 ]; then
    say "Dry run finished: nothing was changed"
    exit 0
fi

say "Checking the uploaded file"
size_remote="$(gh release view "$TAG" --repo "$REPO" --json assets \
    --jq ".assets[] | select(.name == \"Freefall-android-${VERSION}.apk\") | .size")"
size_local="$(wc -c < "$APK" | tr -d ' ')"
[ "$size_remote" = "$size_local" ] || die "uploaded size $size_remote differs from local $size_local"
say "Done: https://github.com/$REPO/releases/tag/$TAG"

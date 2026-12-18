# Task for the coding agent: publish the Android APK as a GitHub Release

Paste this whole file into the agent, or tell it: "Follow
clients/android/RELEASE_HANDOFF.md exactly."

## Goal

Create a GitHub Release on `ajzz1234/freefallmobo` named
**Freefall for Android 0.3.2**, tag `android-v0.3.2`, marked pre-release,
with the file `Freefall-android-0.3.2.apk` attached. Change nothing else:
no code edits, no rebuild, no other branches, no pull request.

## Facts (do not change them)

| What | Value |
|---|---|
| Repository | `ajzz1234/freefallmobo` |
| Branch | `claude/android-port-1797574363` |
| Tag | `android-v0.3.2` (points at the branch's latest commit) |
| APK in the branch | `clients/android/release/Freefall-android-0.3.2.apk` (44,117,907 bytes) |
| APK SHA-256 | `d7f48ba64bf9996a6fe5e28138b3f4da9bacd09eb45e7b4fffe22a48d026cda3` |
| Script that does it | `clients/android/scripts/publish-release.sh` |

The APK is already built and committed. Do **not** rebuild it: a new build
would have a different checksum, and this one is the file that was checked.

## Steps

1. Make sure `git` and the GitHub CLI `gh` are installed
   (https://cli.github.com). Check with `git --version` and `gh --version`.
2. Make sure `gh` is logged in to the account that owns the fork:
   `gh auth status`. If not, run `gh auth login` and let the user finish the
   login in the browser (GitHub.com, HTTPS, log in with a web browser).
   Never ask the user to paste a token into the chat.
3. Get a clone of the fork if there is none:
   `git clone https://github.com/ajzz1234/freefallmobo` then `cd freefallmobo`.
4. First a dry run (changes nothing):
   `DRY_RUN=1 bash clients/android/scripts/publish-release.sh`
   It must end with `Dry run finished: nothing was changed` and show
   `APK checksum OK`. If it stops with `ERROR:`, stop and report the line.
5. Publish: `bash clients/android/scripts/publish-release.sh`
   It must end with `Done: https://github.com/ajzz1234/freefallmobo/releases/tag/android-v0.3.2`.
6. Report that link to the user.

On Windows, run steps 4 and 5 in **Git Bash** (installed with Git for
Windows), not PowerShell or cmd. If Git Bash is not available, use the
manual commands below.

## If the script cannot run: the same thing by hand

From the clone's root folder, in any terminal:

```
git fetch origin claude/android-port-1797574363
git checkout claude/android-port-1797574363
git pull --ff-only origin claude/android-port-1797574363
```

Check the checksum, and stop if it differs from the table above:
- macOS or Linux: `shasum -a 256 clients/android/release/Freefall-android-0.3.2.apk`
- Windows PowerShell: `Get-FileHash clients/android/release/Freefall-android-0.3.2.apk -Algorithm SHA256`
  (it prints the hash in capitals: compare ignoring case)

Then:

```
gh release create android-v0.3.2 clients/android/release/Freefall-android-0.3.2.apk --repo ajzz1234/freefallmobo --target claude/android-port-1797574363 --title "Freefall for Android 0.3.2" --prerelease --notes "Freefall for Android 0.3.2. Install: download the APK on the phone, allow installs from this source, open it, then Settings > Accessibility > Freefall: on. SHA-256: d7f48ba64bf9996a6fe5e28138b3f4da9bacd09eb45e7b4fffe22a48d026cda3"
```

If it says the release already exists, replace only the file:
`gh release upload android-v0.3.2 clients/android/release/Freefall-android-0.3.2.apk --repo ajzz1234/freefallmobo --clobber`

Check: `gh release view android-v0.3.2 --repo ajzz1234/freefallmobo` lists
`Freefall-android-0.3.2.apk` with size 44117907.

## Errors and what they mean

| Message | Meaning | Do |
|---|---|---|
| `checksum mismatch` | The APK file is not the checked one | Stop. Do not publish. Tell the user. |
| `gh is not logged in` / `HTTP 401` | No GitHub login | `gh auth login`, then run again |
| `cannot write` / `HTTP 403` / `HTTP 404` | The login is not the fork's owner | Log in as the owner of `ajzz1234`, then run again |
| `uncommitted changes` | The clone has local edits | Use a fresh clone in a new folder |
| `already exists` (tag) | A release was made before | The script replaces the file; that is fine |

Do not delete tags, releases or branches, and do not force-push.

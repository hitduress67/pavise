# Security

## Supported versions

Only the latest release is supported. If you are on an older version,
update first and check whether the problem is still there. The current
release is listed on the
[releases page](https://github.com/hitduress67/pavise/releases).

## Reporting a vulnerability

Open an issue in the
[issue tracker](https://github.com/hitduress67/pavise/issues) with a
title starting `Security:`. Keep the report short and factual: what
happens, on which version, and the smallest steps to reproduce it.

Do not include exploit code, recordings of other people, your PIN, or
any account or device identifiers in a public issue. If the report
needs a log, attach `pavise.log` only after checking it for anything
personal, and say so in the issue.

I will confirm the report, fix it in a release, and credit the reporter
in the changelog if they want that.

## What to expect

Security reports are handled by the maintainer alone, so a fix can take
some days. A report that affects recordings or the PIN lock is treated
first. There is no bug bounty and no private disclosure channel; the
issue tracker is the channel.

## Scope

In scope: the app code in this repository, the release APKs, and the
build and release workflows. Out of scope: Obtainium, F-Droid, the
Android platform itself, and other apps installed on the same phone.

# SPDX-License-Identifier: Apache-2.0
"""The release notes: a text written for the release and reviewed on the integration branch before its proposal is made.

`docs/release-notes/<version>.md` ends with the link to the version's changelog pages. The proposal records its hash and
no tool changes it; the publisher puts the artifacts before that last line. It is read on GitHub's release page, so its
links are absolute. docs/changelog-preparation.md#release-notes says what it holds.
"""
import re

from changelog_areas import AreaError, directory, rebased

REPOSITORY = "KD5UJC-XYZ/scarab"
# GitHub takes 125,000 characters for a release's text, and the verification receipt that is kept there up to 45,000.
MAX_BYTES = 48 * 1024


class NotesError(ValueError):
    """Release notes that are missing or break one of the rules above."""


def path(version):
    return f"docs/release-notes/{version}.md"


def closing(version):
    return f"[Full changelog](https://github.com/{REPOSITORY}/blob/v{version}/{directory(version)}/README.md)"


def validate(data, version):
    """The notes' text before its closing line."""
    name = path(version)
    if data is None:
        raise NotesError(f"{name} is missing: write the notes of {version} there, land them, and propose again")
    if len(data) > MAX_BYTES:
        raise NotesError(f"{name} is longer than {MAX_BYTES} bytes: the details belong to the changelog pages")
    text = data.decode("utf-8")
    if "\r" in text or "\0" in text or "<!--" in text.removeprefix("<!-- SPDX-License-Identifier: Apache-2.0 -->"):
        raise NotesError(f"{name}: plain lines and no HTML comments")
    body, _, last = text.rstrip("\n").rpartition("\n")
    body = re.sub(r"^<!--.*?-->\n*", "", body).rstrip()
    if last != closing(version) or not body:
        raise NotesError(f"{name}: notes, and as their last line {closing(version)}")

    def relative(target):
        raise NotesError(f"{name}: the link to {target} is relative; it is read on the release page")
    try:
        rebased(body, "", ".", relative)
    except AreaError as error:
        raise NotesError(str(error)) from error
    return body


def with_delivery(data, version, delivery):
    """The published text: the notes, then what was delivered, then the link to the changelog."""
    return f"{validate(data, version)}\n\n{delivery.strip()}\n\n{closing(version)}\n"

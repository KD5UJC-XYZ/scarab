#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Fetches one commit of a repository into a directory: fetch.sh REPOSITORY COMMIT DIRECTORY
set -eu
git init -q "$3"
git -C "$3" fetch -q --depth 1 "https://github.com/IntersectMBO/$1" "$2"
git -C "$3" checkout -q FETCH_HEAD

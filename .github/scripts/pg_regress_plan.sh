#!/usr/bin/env bash
#
# Copyright © 2021-present Arcade Data Ltd (info@arcadedata.com)
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# SPDX-FileCopyrightText: 2021-present Arcade Data Ltd (info@arcadedata.com)
# SPDX-License-Identifier: Apache-2.0
#

# Fork only (humemai/arcadedb, fork issue #121): splits the files of a regression run into shards that run as parallel CI jobs.
#
#   pg_regress_plan.sh FILES SHARDS   FILES is what the workflow gets: empty (the eight files of the syntax corpus), a list, or all
#
# Writes to $GITHUB_OUTPUT (or stdout): `shards`, a JSON list of {"index", "files"}, and `order`, all the files in the order of the
# one-job run. "all" is read the way PgRegressIT reads it: the files of parallel_schedule in its order, then any other file.
# The files go to the shards by turns, so that the big files at the front of the schedule spread over the shards.
set -euo pipefail

TAG=REL_18_7
COMMIT=f5c41f6681c910b3f69951bf6fb97c6d74605d25
files="${1:-}"
shards="${2:-1}"

if [ "$files" = all ]; then
  checkout="$(mktemp -d)"
  git -c advice.detachedHead=false clone --quiet --depth 1 --branch "$TAG" --filter=blob:none --sparse https://github.com/postgres/postgres.git "$checkout"
  git -C "$checkout" sparse-checkout set src/test/regress
  [ "$(git -C "$checkout" rev-parse HEAD)" = "$COMMIT" ] || { echo "$TAG is not $COMMIT" >&2; exit 1; }
  regress="$checkout/src/test/regress"
  list="$({
    sed -n 's/^test: //p' "$regress/parallel_schedule" | tr ' ' '\n' | sed '/^$/d'
    (cd "$regress/sql" && ls | sed -n 's/\.sql$//p' | LC_ALL=C sort)
  } | awk '!seen[$0]++' | paste -sd, -)"
  rm -rf "$checkout"
elif [ -z "$files" ]; then
  list=case,join,limit,select,select_distinct,select_having,select_implicit,strings
  shards=1
else
  list="$files"
  shards=1
fi

python3 - "$list" "$shards" <<'PY'
import json
import os
import sys

names = [name for name in sys.argv[1].split(",") if name]
count = max(1, min(int(sys.argv[2]), len(names)))
shards = [{"index": index, "files": ",".join(names[index::count])} for index in range(count)]
lines = ["shards=" + json.dumps(shards, separators=(",", ":")), "order=" + ",".join(names)]
out = os.environ.get("GITHUB_OUTPUT")
if out:
    with open(out, "a", encoding="utf-8") as handle:
        handle.write("\n".join(lines) + "\n")
else:
    print("\n".join(lines))
PY

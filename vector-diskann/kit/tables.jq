# tables.jq: every table of a label's summary and of the comparison, from results.jsonl files. jq -rn -f tables.jq --arg mode label|compare FILE...
def median: sort | if length == 0 then null elif length % 2 == 1 then .[(length - 1) / 2] else (.[length / 2 - 1] + .[length / 2]) / 2 end;
def sig: if . == null then "-" elif . == 0 then "0" else (. as $v | (($v | fabs | log10 | floor) - 3) as $e
    | if $e >= 0 then ($v | round) else (pow(10; -$e)) as $f | (($v * $f | round) / $f) end | tostring) end;
def spread: if length == 0 then "-" elif length == 1 then (.[0] | sig) else "\(median | sig) [\(min | sig) to \(max | sig)]" end;
def row(cells): "| " + (cells | map(tostring) | join(" | ")) + " |";
def table(head): row(head), row(head | map("---"));
# the pairs that claims are about, each at its own target
# set: the label's set of arms, "" or "float" (run_ab.sh)
def pairs: [
  {set: "", name: "int8 against 8 bit", point: "int8", arms: ["jvector-int8", "diskann-8"]},
  {set: "", name: "binary against 1 bit", point: "binary", arms: ["jvector-binary", "diskann-1"]},
  {set: "", name: "float against 8 bit", point: "int8", arms: ["jvector-float", "diskann-8"]},
  {set: "float", name: "float against 32 bit", point: "float", arms: ["jvector-float", "diskann-32"]}];
def gb: . / 1e9;
[inputs | . + {file: input_filename}] as $all
| ($all | group_by(.file) | map({meta: (map(select(.phase == "meta")) | first), verdict: (map(select(.phase == "verdict")) | last), lines: .})
    | map(select(.meta != null))) as $files
# in a label's own summary the verdict line is not there yet: the label is shown either way
| ($files | map(select($mode == "label" or (.verdict.ok == true)))) as $use
# one record per figure: group, batch, repeat, arm, the search point if it is one's, metric, value
| [ $use[] | .meta as $m | (.verdict.throttled != true) as $times_ok | .lines[] | . as $l
    | {set: ($m.set // ""), group: $m.group, batch: $m.batch, rep: $m.rep, arm: $l.arm} as $k
    | def r($metric; $value; $timed): select($value != null and ($timed | not or $times_ok)) | $k + {point: null, metric: $metric, value: $value};
      def p($metric; $value; $timed): r($metric; $value; $timed) | .point = $l.point;
    if $l.phase == "build" then
        r("build: complete s"; $l.complete_seconds; true), r("build: CPU s"; $l.cpu_seconds; true), r("build: graph file MB"; $l.graph_file_bytes / 1e6; false),
        r("build: rows no path reaches"; $l.unreachable; false)
    elif $l.phase == "effort" and $m.group == "build" then p("tuning queries: recall@10 at the chosen effort"; $l.recall; false), p("chosen effort"; $l.effort; false)
    elif $l.phase == "search" then
        (if $m.group == "rescore" then "rescoring \(if $l.rescore then "on" else "off" end)" else "search" end) as $kind
        | "\($kind), \($l.threads) thread(s)" as $s
        | p("\($s): p50 us"; $l.search.p50_us; true), p("\($s): p99 us"; $l.search.p99_us; true),
          p("\($s): searches/s"; $l.searches_per_second; true), p("\($s): CPU us/search"; $l.cpu_us_per_search; true)
    elif $l.phase == "recall" then
        (if $m.group == "rescore" then "rescoring \(if $l.rescore then "on" else "off" end)" else "search" end) as $kind
        | p("\($kind): test-query recall@10"; $l.recall; false), p("\($kind): effort"; $l.effort; false),
          p("\($kind): stored vectors read"; $l.stored_vectors_read; false),
          p("\($kind): candidates scored again"; (if $l.rescore then $l.candidates else null end); false)
    elif $l.phase == "write" then
        r("insert: commit p50 ms"; $l.commit.p50_us / 1000; true), r("insert: commit p99 ms"; $l.commit.p99_us / 1000; true),
        r("insert: wall s of the commits"; $l.insert_seconds; true), r("insert: CPU s of the commits"; $l.insert_cpu_seconds; true),
        # an arm that did not catch up has no time until nothing is left: what was waited is the kit's limit, not the arm's time
        (select($l.settled != false) |
        r("insert: wall s after the last commit until nothing is left"; $l.settle_seconds; true),
        r("insert: CPU s after the last commit until nothing is left"; $l.settle_cpu_seconds; true),
        r("insert: wall s, first commit until nothing is left"; $l.insert_seconds + $l.settle_seconds; true),
        r("insert: CPU s, first commit until nothing is left"; $l.insert_cpu_seconds + $l.settle_cpu_seconds; true),
        r("insert: graph rebuild s, until nothing is left"; $l.rebuild_seconds_settled; true)),
        r("insert beside a searcher and a writer: rows/s"; $l.beside.rows_per_second; true),
        r("insert beside: search p99 ms"; $l.beside.search.p99_us / 1000; true)
    elif $l.phase == "close" and $m.group == "insert" then r("insert: close s"; $l.seconds; true), r("insert: close CPU s"; $l.cpu_seconds; true)
    elif $l.phase == "peak" and $l.arm != "all"
        and (($m.group == "build" and ($l.step == "build" or $l.step == "save"))
          or ($m.group == "search" and ($l.step == "load" or $l.step == "search"))
          or ($m.group == "insert" and ($l.step == "load" or $l.step == "insert" or $l.step == "catch-up" or $l.step == "insert-beside"))) then
        "memory, step \($l.step)" as $s
        | r("\($s): heap+outside at once GB"; $l.simultaneous_bytes | gb; false), r("\($s): outside heap GB"; $l.outside_bytes | gb; false),
          r("\($s): RSS anonymous GB"; $l.rss_anon_bytes | gb; false), r("\($s): PSS GB"; $l.pss_bytes | gb; false),
          r("\($s): RSS file-backed GB"; $l.rss_file_bytes | gb; false)
    elif $l.phase == "least" then
        r("smallest heap, \($l.task): MB" + (if $l.or_less then " (or less)" else "" end); $l.heap_mb; false),
        r("smallest heap, \($l.task): outside heap MB"; $l.outside_mb; false),
        r("smallest total memory, \($l.task): MB (heap + outside + 512)"; $l.total_mb; false)
    else empty end ] as $records
| ([ $use[] | .meta.rep as $rep | .lines[] | select(.phase == "target") | . + {rep: $rep} ] | unique_by([.rep, .point])) as $targets
| ($targets | map({key: "\(.rep)/\(.point)", value: .recall}) | from_entries) as $wanted
# arms whose tuned effort stays below the target on the tuning queries
| ([ $records[] | select(.metric == "tuning queries: recall@10 at the chosen effort") | select(.value < $wanted["\(.rep)/\(.point)"] - 0.002) ]) as $short
| ($files | map(select($mode == "compare" and .verdict.ok != true) | .meta.label)) as $bad
| (if ($bad | length) > 0 then "Left out, not valid: " + ($bad | join(", ")) + "\n" else empty end),
  ($use | map(select(.verdict.throttled == true) | .meta.label) | if length > 0 then "Times left out (thermal throttling over 5%): " + join(", ") + "\n" else empty end),
  ($short[] | "**\(.arm) never reaches \($wanted["\(.rep)/\(.point)"] | sig)** (build r\(.rep): \(.value | sig)). Its pair is not at equal recall.\n"),
  ([ $use[] | .meta.label as $label | .lines[] | select(.phase == "limit") | "**\(.arm): \(.what)** (\($label), step \(.step)). This is the arm's result.\n" ] | unique[]),
  (if ($targets | length) > 0 then
      "\n## Targets (rescoring off)\n", table(["build", "pair", "ceilings at any effort", "target recall@10"]),
      ($targets[] | row(["r\(.rep)", .point, (.ceilings | to_entries | map("\(.key) \(.value | sig)") | join(", ")), (.recall | sig)])), ""
   else empty end),
  ([ $records[] | select(.metric == "search: test-query recall@10") | $wanted["\(.rep)/\(.point)"] as $w | select($w != null) | select((.value - $w) | fabs > 0.005)
      | "\(.arm) r\(.rep): \(.value | sig), wanted \($w | sig)" ] | if length > 0 then "**Test-query recall more than 0.005 from the target:** " + join("; ") + "\n" else empty end),
  ( $records | map(select(.group == "build" or .group == "search" or .group == "rescore" or .group == "insert")) | group_by([.set, .group, .batch])[]
    | . as $g | $g[0] as $f
    | pairs[] | select(.set == $f.set) as $pair
    | ($g | map(select((.arm as $a | $pair.arms | index($a)) and (.point == null or .point == $pair.point)))) as $mine
    | select(($mine | length) > 0)
    # an index without codes has nothing to rescore
    | select($f.group != "rescore" or $pair.arms[0] != "jvector-float")
    | "\n## \($f.group)" + (if $f.batch then ", \($f.batch) rows per commit" else "" end) + ": \($pair.name), target recall \([$targets[] | select(.point == $pair.point) | .recall] | unique | map(sig) | join(" / "))\n",
      (if ($pair.arms | length) == 2 then
          table(["figure", $pair.arms[0] + " median [range]", $pair.arms[1] + " median [range]", $pair.arms[0] + " per run", $pair.arms[1] + " per run",
              $pair.arms[1] + " / " + $pair.arms[0] + ", median [range] of the repeats"])
       else table(["figure", $pair.arms[0] + " median [range]", "per run"]) end),
      ( $mine | group_by(.metric)[] | . as $rows | $rows[0].metric as $metric
        | ($pair.arms | map(. as $a | $rows | map(select(.arm == $a)) | sort_by(.rep))) as $by
        | ($by | map(map(.value))) as $v
        | ($by | map(map("r\(.rep) \(.value | sig)") | join(", "))) as $each
        | if ($pair.arms | length) == 2 then
            ([ $by[0][] | . as $x | $by[1][] | select(.rep == $x.rep) | select($x.value != 0) | .value / $x.value ]) as $q
            | row([$metric, ($v[0] | spread), ($v[1] | spread), $each[0], $each[1], ($q | spread)])
          else row([$metric, ($v[0] | spread), $each[0]]) end ) ),
  ( $records | map(select(.group == "leastbuild" or .group == "leastsearch" or .group == "leastsearchcache")) | if length == 0 then empty else
      "\n## Smallest heap (one bisection per arm, n=1)\n", table(["arm", "figure", "value"]),
      (sort_by([.metric, .arm])[] | row([.arm, .metric, (.value | sig)])) end )

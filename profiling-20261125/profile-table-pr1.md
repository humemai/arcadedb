| task | P mean us | S mean us | P/S | P bytes/call | S bytes/call | parse | catalog build | planner (incl. catalog) | execute | TableSource.row | GROUP BY loop |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| t1 | 37.1 | 18.5 | 2.01 | 48,186 | 11,682 | 0.0% | 43.5% | 58.7% | 33.3% | 5.8% | 0.0% |
| t5 | 91.3 | 61.2 | 1.49 | 128,836 | 65,408 | 0.0% | 9.3% | 35.0% | 62.7% | 26.4% | 0.0% |

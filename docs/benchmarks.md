# Local benchmark measurements

These local measurements cover release 0.1.0. The independent read-only audit verified 1,000,000 signed records across 101 streams in 299.9 seconds. Its corpus digest was `e0e1f504e7f0d111ef7d713d008547ccef270519c117a1726e55e2110055e367`. A separate recovery run interrupted the verification worker at sequence 128. Its replacement verified all 100,000 records and issued a checkpoint on attempt two, 207.3 seconds after the interruption.

| Release measure | Measured | Target |
| --- | ---: | ---: |
| Combined sustained ingestion | 424.5 records/s | 1,000 records/s |
| Single / batch HTTP P95 | 75.5 / 239.9 ms | 200 ms |
| Warmed browse / text / payload P95 | 43.2 / 82.8 / 94.2 ms | 500 ms |
| Full verification of 100,000 records, worker time | 161.2 s | 60 s |

[Workload and reproduction steps](running-benchmarks.md)

Intel(R) Core(TM) Ultra 5 235U
29.9.3 / Docker Desktop / 14 logical CPUs / 16483942400 bytes

Container, project, and Java package labels in the published benchmark files use the current LedgerLog name. The measurements and corpus digest are from the original run.

Four sustained clients ran for ten minutes per pass. Two sent singles and two sent batches of 32. Rates use wall-clock duration including signing and receipt checks. HTTP latency includes failed attempts and excludes fixture generation.

| Pass | Workload | Records or queries | Per second | P50 ms | P95 ms | P99 ms | HTTP errors |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| a | single | 26021 | 43.4 | 36.4 | 79.2 | 122.1 | 0 |
| a | batch | 216800 | 361.3 | 148.0 | 264.7 | 409.0 | 0 |
| a | burst | 800 | 79.9 | 38.0 | 1093.8 | 1582.1 | 356 |
| a | browse | 40 | 6.3 | 42.9 | 1105.5 | 1109.6 | 0 |
| a | text | 40 | 6.3 | 37.2 | 1237.8 | 1256.7 | 0 |
| a | payload | 40 | 6.3 | 37.8 | 381.9 | 392.0 | 0 |
| a | verify | 100000 | 550.1 | 181791.0 | 181791.0 | 181791.0 | 0 |
| b | single | 26011 | 43.3 | 37.4 | 75.5 | 107.2 | 0 |
| b | batch | 228736 | 381.2 | 141.9 | 239.9 | 358.1 | 0 |
| b | burst | 800 | 103.7 | 45.0 | 286.7 | 355.0 | 175 |
| b | browse | 40 | 6.7 | 70.8 | 3017.0 | 3023.3 | 0 |
| b | text | 40 | 6.7 | 33.6 | 783.0 | 784.3 | 0 |
| b | payload | 40 | 6.7 | 38.9 | 285.7 | 287.1 | 0 |
| b | verify | 100000 | 616.3 | 162260.0 | 162260.0 | 162260.0 | 0 |

Search rates use the entire mixed search run. Burst rates include the six-second synchronization period. Each verifier percentile is one full 100k scan.

## Sampled container resources

CPU uses 100% per logical CPU. Memory uses Docker working-set readings.

| Pass and scenario | Service | Samples | Mean CPU % | Peak CPU % | Peak MiB |
| --- | --- | ---: | ---: | ---: | ---: |
| a-burst | api | 1 | 376.7 | 376.7 | 467.1 |
| a-burst | fixtures | 1 | 0.0 | 0.0 | 25.6 |
| a-burst | frontend | 1 | 17.1 | 17.1 | 14.0 |
| a-burst | k6 | 1 | 39.4 | 39.4 | 55.5 |
| a-burst | minio | 1 | 60.3 | 60.3 | 294.8 |
| a-burst | postgres | 1 | 112.6 | 112.6 | 209.1 |
| a-burst | worker | 1 | 3.8 | 3.8 | 294.1 |
| a-search | api | 1 | 149.4 | 149.4 | 495.4 |
| a-search | fixtures | 1 | 0.0 | 0.0 | 25.6 |
| a-search | frontend | 1 | 0.3 | 0.3 | 13.4 |
| a-search | k6 | 1 | 3.7 | 3.7 | 12.6 |
| a-search | minio | 1 | 10.6 | 10.6 | 293.5 |
| a-search | postgres | 1 | 9.2 | 9.2 | 226.8 |
| a-search | worker | 1 | 2.0 | 2.0 | 295.1 |
| a-sustained | api | 70 | 266.5 | 447.2 | 505.4 |
| a-sustained | fixtures | 70 | 14.0 | 19.1 | 26.7 |
| a-sustained | frontend | 70 | 10.0 | 23.7 | 15.9 |
| a-sustained | k6 | 70 | 28.5 | 37.0 | 28.0 |
| a-sustained | minio | 70 | 63.9 | 98.5 | 303.5 |
| a-sustained | postgres | 70 | 76.0 | 139.3 | 277.3 |
| a-sustained | worker | 70 | 4.0 | 21.8 | 294.8 |
| a-verify | api | 23 | 3.5 | 12.4 | 506.2 |
| a-verify | fixtures | 23 | 0.0 | 0.0 | 25.7 |
| a-verify | frontend | 23 | 1.1 | 10.4 | 13.4 |
| a-verify | k6 | 23 | 1.6 | 2.5 | 12.1 |
| a-verify | minio | 23 | 2.5 | 13.7 | 293.7 |
| a-verify | postgres | 23 | 7.5 | 24.6 | 234.6 |
| a-verify | worker | 23 | 115.4 | 227.4 | 308.0 |
| b-burst | api | 1 | 0.3 | 0.3 | 483.9 |
| b-burst | fixtures | 1 | 0.0 | 0.0 | 34.5 |
| b-burst | frontend | 1 | 0.0 | 0.0 | 11.5 |
| b-burst | k6 | 1 | 0.9 | 0.9 | 42.3 |
| b-burst | minio | 1 | 6.4 | 6.4 | 293.9 |
| b-burst | postgres | 1 | 0.9 | 0.9 | 267.9 |
| b-burst | worker | 1 | 1.4 | 1.4 | 307.7 |
| b-recovery | api | 27 | 4.5 | 12.3 | 325.3 |
| b-recovery | fixtures | 27 | 1.6 | 2.9 | 58.5 |
| b-recovery | frontend | 27 | 1.1 | 8.9 | 13.1 |
| b-recovery | minio | 27 | 1.9 | 10.3 | 74.8 |
| b-recovery | postgres | 27 | 9.3 | 27.2 | 185.6 |
| b-recovery | worker | 27 | 122.3 | 276.0 | 316.1 |
| b-sustained | api | 69 | 281.9 | 460.2 | 510.7 |
| b-sustained | fixtures | 69 | 14.7 | 17.7 | 35.1 |
| b-sustained | frontend | 69 | 10.0 | 24.2 | 17.2 |
| b-sustained | k6 | 69 | 29.9 | 35.8 | 26.8 |
| b-sustained | minio | 69 | 66.7 | 99.9 | 305.8 |
| b-sustained | postgres | 69 | 65.0 | 188.0 | 303.2 |
| b-sustained | worker | 69 | 4.9 | 21.7 | 310.7 |
| b-verify | api | 21 | 2.4 | 16.0 | 507.1 |
| b-verify | fixtures | 21 | 0.0 | 0.0 | 34.2 |
| b-verify | frontend | 21 | 0.7 | 5.4 | 13.0 |
| b-verify | k6 | 21 | 1.4 | 2.3 | 12.0 |
| b-verify | minio | 21 | 2.6 | 16.1 | 296.7 |
| b-verify | postgres | 21 | 8.3 | 17.0 | 278.6 |
| b-verify | worker | 21 | 96.9 | 109.2 | 315.5 |

## Stored evidence

| Signed records | Streams | Mean wire bytes | Table and indexes, bytes/record |
| ---: | ---: | ---: | ---: |
| 10000 | 1 | 1035.8 | 3108.0 |
| 100000 | 1 | 1036.8 | 2686.6 |
| 1000000 | 101 | 1036.7 | 2503.6 |

Verified 1000000 stored Ed25519 signatures and hash links across 101 streams. All three prefix digests matched.

After interruption at sequence 128, attempt 2 verified 100000 records in 207.3 seconds from interruption (482.5 records/s).

## Profiling comparison

| Measure | A | B |
| --- | ---: | ---: |
| Profiled API execution samples | 60740 | 65095 |
| Execution samples with canonicalization or Jackson frames | 9156 | 9583 |
| Execution samples with signature or EdDSA frames | 44758 | 48545 |
| Recorded parks with pool-acquisition frames | 29 | 20 |
| Peak sampled API pool connections | 4 | 4 |
| Samples with a PostgreSQL lock waiter / pool samples | 5 / 70 | 1 / 69 |
| Inserted rows per SQL execution | 1.0 | 7.7 |
| Worker time for 100k records (seconds) | 180.9 | 161.2 |
| Burst completion P95 including retries (ms) | 3888.6 | 1499.7 |

The SQL totals include the sustained and burst workloads. JVM samples and pool observations cover sustained ingestion.

## Application search comparison

Both API versions ran the same authenticated workload against the preserved database with the worker stopped. Each had a separate warm-up before the measured run.

| Search | Original P50 / P95 / P99 (ms) | Revised P50 / P95 / P99 (ms) | Requests per version |
| --- | ---: | ---: | ---: |
| browse | 67.8 / 106.5 / 139.7 | 21.3 / 43.2 / 49.6 | 40 |
| text | 54.7 / 78.2 / 88.0 | 42.8 / 82.8 / 99.0 | 40 |
| payload | 61.5 / 115.1 / 150.9 | 51.1 / 94.2 / 112.6 | 40 |

The original cold warm-up had 4 invalid responses. The revised warm-up had 0. PostgreSQL retained its cache across the API rebuild.

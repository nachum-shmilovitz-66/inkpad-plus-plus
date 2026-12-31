# Parquet files for the tests

Made-up data, written on 31 December 2026 with PyArrow 27.0.0, DuckDB 2.0.1 and, for what these no longer write (LZO, the
older LZ4, BIT_PACKED levels, BSON, enum, geography), a small Parquet writer of our own around the real LZO library.

Beside each `x.parquet` is `x.txt`, the text Inkpad++ shows for it, on every platform the same byte for byte. Its values were
compared with those the writing program gives. A file without a text holds the same table as `compression-none`.
`ParquetSamplesTests` (Swift) and `ParquetSamplesTest` (Kotlin) check them.

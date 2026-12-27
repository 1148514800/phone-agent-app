import csv
import gzip
from pathlib import Path
import tempfile
import unittest

from task_trace import export, samples


class TaskTraceReportTest(unittest.TestCase):
    def test_task_totals_keep_failures_and_ignore_unrelated_logs(self):
        with tempfile.TemporaryDirectory() as temp:
            log = Path(temp, "trace.log")
            prefix = Path(temp, "stages")
            log.write_text(
                "arbitrary unrelated text\n"
                "PAOS_TRACE write true 1 true TASK,1,1000,OK,0,0 MODEL,2,100,OK,0,0 MODEL,3,200,OK,0,0\n"
                "PAOS_TRACE write true 2 false TASK,4,8000,ERROR,0,0 RPC_CALL,4,100,TIMEOUT,8,0\n",
                encoding="utf-16")
            export(log, prefix)
            archive = prefix.with_suffix(".txt.gz")
            self.assertNotIn(b"unrelated", gzip.decompress(archive.read_bytes()))
            self.assertEqual(2, len(list(samples(archive))))
            with prefix.with_suffix(".tsv").open() as stream:
                rows = {(r["cohort"], r["stage"]): r for r in csv.DictReader(stream, delimiter="\t")}
            self.assertEqual("4.500", rows["all", "TASK"]["p50_us"])
            self.assertEqual("8.000", rows["all", "TASK"]["p95_us"])
            self.assertEqual("1", rows["all", "TASK"]["failures"])
            self.assertEqual("0.300", rows["success", "MODEL"]["max_us"])
            self.assertEqual("TIMEOUT=1", rows["failure", "RPC_CALL"]["outcomes"])

    def test_missing_or_duplicate_task_and_invalid_samples_fail(self):
        valid = "PAOS_TRACE write true 1 true TASK,1,1000,OK,0,0\n"
        with tempfile.TemporaryDirectory() as temp:
            log = Path(temp, "trace.log")
            for data in ("", valid * 2, valid.replace("TASK", "RUN"),
                         valid.replace("1000", "raw"), valid.replace("write", "personal")):
                log.write_text(data)
                with self.assertRaises(ValueError):
                    list(samples(log))

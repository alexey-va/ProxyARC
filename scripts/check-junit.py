"""Verify Gradle's XML, including reports restored from the unit-test cache."""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


directory = Path(sys.argv[1])
reports = sorted(directory.glob("TEST-*.xml"))
if not reports:
    raise SystemExit(f"No JUnit reports in {directory}")

for report in reports:
    suite = ET.parse(report).getroot()
    cases = suite.findall("testcase")
    if not cases or len(cases) != int(suite.attrib["tests"]):
        raise SystemExit(f"Empty or incomplete suite in {report}")
    for case in cases:
        if any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
            raise SystemExit(f"Test did not pass in {report}: {case.get('name')}")
    if any(int(suite.get(key, "0")) for key in ("skipped", "failures", "errors")):
        raise SystemExit(f"Unsuccessful suite in {report}")

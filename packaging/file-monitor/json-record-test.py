import base64
import json
import subprocess
import sys


line = subprocess.check_output([sys.argv[1], "--json-example"])
assert line.endswith(b"\n") and line.count(b"\n") == 1
record = json.loads(line)
raw = b'a\n{"type":"FINISH"}\\\xff\xe2\x80\xa8'
assert record["type"] == "OP"
assert record["schema"] == 1
assert record["previousUsbPath"] == 'folder/abc"\n.txt'
assert record["fileName"] == raw.decode("utf-8", errors="replace")
assert record["fileNameLossy"] is True
assert base64.b64decode(record["fileNameB64"], validate=True) == raw
print("JSON Lines round trip passed")

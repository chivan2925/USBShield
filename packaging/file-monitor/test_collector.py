import json
import os
import stat
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

import collector


class CollectorTest(unittest.TestCase):
    def test_inventory_cannot_follow_link_outside_scope(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "usb"
            root.mkdir()
            (root / "nested").mkdir()
            (root / "nested" / "tệp").write_bytes(b"123")
            private = Path(directory) / "outside"
            private.write_bytes(b"private")
            (root / "link").symlink_to(private)
            with os.scandir(root) as entries:
                self.assertEqual(len(list(entries)), 2)
            fd = os.open(root, os.O_RDONLY | os.O_DIRECTORY)
            try:
                mount = collector.mount_id(fd)
            finally:
                os.close(fd)
            items, partial = collector.inventory(root, mount)
            self.assertTrue(partial)
            self.assertEqual({item["relativePath"] for item in items}, {"nested", "nested/tệp"})
            self.assertEqual(next(item["size"] for item in items if item["kind"] == "FILE"), 3)
            self.assertEqual(collector.inventory(root, mount + 1), ([], True))

    def test_single_open_is_observed_without_host_path(self):
        usb = Path("/media/test/usb")
        host = Path("/srv/pilot")
        volume = (1, "8:1", usb, "UsbHash", "00000000-0000-0000-0000-000000000001")
        ref = {"side": "USB", "relativePath": "input"}
        fields = {"arch": "c000003e", "syscall": "257", "success": "yes", "pid": "100",
                  "a2": "0", "uid": "1000", "auid": "4294967295"}
        group = fields, 0, [("NORMAL", str(usb / "input"))], 1_750_000_000.0
        with patch.object(collector, "scoped_path", return_value=(ref, volume)):
            value = collector.observation(group, {usb: volume}, host, collector.CopyEvidence())
        self.assertEqual(value["operation"], "OPEN_READ")
        self.assertEqual(value["source"], ref)
        self.assertIsNone(value["destination"])
        self.assertIsNone(value["auditUid"])
        with patch.object(collector, "scoped_path", return_value=(ref, volume)):
            for flags in ("", "invalid", format(os.O_PATH, "x")):
                self.assertIsNone(collector.observation((dict(fields, a2=flags), *group[1:]),
                                                        {usb: volume}, host, collector.CopyEvidence()))

    def test_copy_inference_requires_positive_kernel_result_and_verified_descriptors(self):
        usb = Path("/media/test/usb")
        host = Path("/srv/pilot")
        volume = (1, "8:1", usb, "UsbHash", "00000000-0000-0000-0000-000000000001")
        paths = {str(usb / "source"): ({"side": "USB", "relativePath": "source"}, volume),
                 str(host / "target"): ({"side": "HOST", "relativePath": "target"}, None)}
        fields = {"arch": "c000003e", "syscall": "326", "success": "yes", "pid": "100",
                  "a0": "3", "a2": "4", "exit": "124", "uid": "1000"}
        epoch = 1_750_000_000.0
        evidence = collector.CopyEvidence()
        evidence.opened[(100, 23, "1000", 3)] = (epoch, str(usb / "source"), False)
        evidence.opened[(100, 23, "1000", 4)] = (epoch, str(host / "target"), True)
        group = fields, 0, [], epoch + 1
        with patch.object(collector, "process_start", return_value=23), \
             patch.object(collector, "scoped_path", side_effect=lambda path, *_: paths[path]), \
             patch.object(collector.os, "readlink", side_effect=[str(usb / "source"), str(host / "target")]):
            value = collector.observation(group, {usb: volume}, host, evidence)
        self.assertEqual((value["operation"], value["evidence"], value["result"]), ("COPY", "INFERRED", "UNKNOWN"))
        with patch.object(collector, "process_start", return_value=99):
            self.assertIsNone(collector.observation(group, {usb: volume}, host, evidence))
        with (patch.object(collector, "process_start", return_value=23),
              patch.object(collector.os, "readlink", side_effect=PermissionError)):
            self.assertIsNone(collector.observation(group, {usb: volume}, host, evidence))
        self.assertIsNone(collector.observation((dict(fields, success="no", exit="-18"), 0, [], epoch),
                                               {usb: volume}, host, evidence))

    def test_queue_restarts_in_order_and_marks_capacity_loss(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            def mkdir(path, *_):
                path.mkdir(exist_ok=True)

            with patch.object(collector, "setup_dir", side_effect=mkdir), \
                 patch.object(collector.grp, "getgrnam"), patch.object(collector.pwd, "getpwnam"), \
                 patch.object(collector, "MAX_FILES", 1), \
                 patch.object(collector, "trusted_read", side_effect=lambda path, _: (path.read_bytes(), 0)):
                first = collector.Queue(root)
                self.assertFalse(first.accept_endpoint("EP-1"))
                self.assertFalse(first.bootstrap("EP-1", "incorrect", 40))
                self.assertTrue(first.bootstrap("EP-1", first.bootstrap_nonce, 40))
                self.assertTrue(first.accept_endpoint("EP-1"))
                first.put("EP-1", {"operation": "OPEN_READ"})
                first.put("EP-1", {"operation": "OPEN_WRITE"})
                resumed = collector.Queue(root)
                self.assertTrue(resumed.accept_endpoint("EP-1"))
                self.assertEqual(resumed.endpoint_gaps("EP-1")[0], 3)
                self.assertIsNotNone(resumed.endpoint_gaps("EP-1")[1])
                self.assertFalse(resumed.accept_endpoint("EP-2"))
                resumed.put("EP-2", {"status": "BLOCKED_QUEUE_SCOPE"}, revision="a" * 64)
                files = list(resumed.exchange.glob("[0-9]*.json"))
                self.assertEqual(len(files), 1)
                self.assertEqual(json.loads(files[0].read_bytes())["sequence"], 41)
                snapshot = json.loads((resumed.exchange / "snapshot.json").read_bytes())
                self.assertGreater(snapshot["sequence"], 1)
                self.assertEqual((snapshot["payload"]["gaps"], snapshot["payload"]["lastGapAt"]), (0, None))
                self.assertEqual((snapshot["endpointId"], snapshot["revision"]), ("EP-2", "a" * 64))
                self.assertEqual(resumed.endpoint_gaps("EP-1")[0], 3)
                files[0].rename(root / "retired.json")
                self.assertTrue(resumed.accept_endpoint("EP-2"))
                self.assertEqual(resumed.endpoint_gaps("EP-2"), (0, None))
                resumed.gap()
                self.assertEqual(resumed.endpoint_gaps("EP-2")[0], 1)
                resumed.put("EP-2", {"operation": "OPEN_READ"})
                following = next(resumed.exchange.glob("[0-9]*.json"))
                self.assertGreater(json.loads(following.read_bytes())["sequence"], snapshot["sequence"])
                self.assertEqual(json.loads((root / "retired.json").read_bytes())["endpointId"], "EP-1")

    def test_host_rule_root_rejects_user_owned_or_symlink_ancestors(self):
        path = Path("/srv/pilot")
        root = SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_uid=0)
        user = SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_uid=1000)
        link = SimpleNamespace(st_mode=stat.S_IFLNK | 0o777, st_uid=0)
        with patch.object(Path, "lstat", side_effect=[root, root, root]):
            self.assertTrue(collector.protected_chain(path))
        for ancestor in (user, link, SimpleNamespace(st_mode=stat.S_IFDIR | 0o775, st_uid=0)):
            with patch.object(Path, "lstat", side_effect=[root, ancestor, root]):
                self.assertFalse(collector.protected_chain(path))

    def test_audit_group_requires_all_path_records_including_parents(self):
        queue = Mock(checkpoint={"gaps": 0})
        host = Path("/srv/pilot")
        with patch.object(collector.Collector, "host_key", return_value=(1, 1)):
            instance = collector.Collector(queue, host)
        instance.binding = ("EP-1", "a" * 64)
        with (patch.object(collector.time, "monotonic", return_value=1),
              patch.object(collector, "observation", return_value={"operation": "OPEN_READ"}) as observation):
            instance.group_line('type=SYSCALL msg=audit(1750000000.1:7): items=2 key="usbshield_f1"')
            instance.group_line('type=PATH msg=audit(1750000000.1:7): item=0 nametype=PARENT name="/media/test/"')
            instance.flush_groups(1.5)
            observation.assert_not_called()
            instance.group_line('type=PATH msg=audit(1750000000.1:7): item=1 nametype=NORMAL name="/media/test/file"')
            instance.flush_groups(1.8)
            observation.assert_called_once()
            self.assertEqual(observation.call_args.args[0][2], [("NORMAL", "/media/test/file")])
            queue.put.assert_called_once_with("EP-1", {"operation": "OPEN_READ"})
            instance.group_line('type=SYSCALL msg=audit(1750000000.2:8): items=1 key="usbshield_f1"')
            instance.flush_groups(4)
            queue.gap.assert_called_once()
            self.assertFalse(instance.groups)


if __name__ == "__main__":
    unittest.main()

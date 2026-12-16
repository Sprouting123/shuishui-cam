"""Offline smoke tests. Only the IPv4 loopback interface is opened."""
import http.client
from ipaddress import IPv4Network
from pathlib import Path
import tempfile
import threading
import unittest
import zipfile

from PIL import Image

import serve_update as app


class UpdateTest(unittest.TestCase):
    def test_address_policy(self):
        choices = [("198.18.0.1/15", "1"), ("10.0.3.15/255.255.0.0", "1"),
                   ("192.168.1.50/255.255.255.0", "1"), ("172.16.4.7/26", "0")]
        self.assertEqual(app.choose_ip(choices), ("192.168.1.50", IPv4Network("192.168.1.0/24")))
        self.assertEqual(app.choose_ip(choices, "10.0.3.15")[1], IPv4Network("10.0.3.0/24"))
        self.assertEqual(app.choose_ip(choices, "172.16.4.7")[1], IPv4Network("172.16.4.0/26"))
        for invalid in ["0.0.0.0", "198.18.0.1", "127.0.0.1", "8.8.8.8"]:
            with self.assertRaises(ValueError):
                app.choose_ip(choices + [(invalid + "/24", "1")], invalid)
        with self.assertRaises(ValueError):
            app.choose_ip(choices, "192.168.1.25")  # private but not a local interface

    def test_loopback(self):
        with tempfile.TemporaryDirectory(prefix="环回-", dir=Path(__file__).parent) as tmp:
            local = Path(tmp)
            token = app.get_token(local)
            self.assertEqual(token, app.get_token(local))
            self.assertEqual(len(token), 16)
            apk = local / app.APK.name
            original, version = app.snapshot(app.APK)
            apk.write_bytes(original)
            with app.UpdateServer(("127.0.0.1", 0), IPv4Network("127.0.0.0/24"), token, apk) as server:
                self.assertFalse(server.verify_request(None, ("192.168.1.50", 1234)))
                self.assertFalse(server.verify_request(None, ("127.0.1.1", 1234)))
                self.assertTrue(server.verify_request(None, ("127.0.0.1", 1234)))
                app.write_links(local, server.url)
                self.assertEqual((local / "update-url.txt").read_text().strip(), server.url)
                with Image.open(local / "update-qr.png") as image:
                    self.assertEqual(image.format, "PNG")
                    self.assertEqual(image.height, image.width)
                    self.assertEqual(image.getpixel((47, 47)), 255)
                    self.assertEqual(image.getpixel((48, 48)), 0)

                def request(path, status, method="GET", host=None):
                    connection = http.client.HTTPConnection(*server.server_address, timeout=2)
                    try:
                        connection.request(method, path, headers={"Host": host or server.authority})
                        response = connection.getresponse()
                        body = response.read()
                        self.assertEqual(response.status, status)
                        if status == 200:
                            self.assertEqual(response.headers["Cache-Control"], "no-store")
                        return body, response.headers
                    finally:
                        connection.close()

                worker = threading.Thread(target=server.serve_forever, args=(.02,), daemon=True)
                worker.start()
                try:
                    page, _ = request(server.home, 200)
                    self.assertIn(version.encode(), page)
                    self.assertIn(server.download.encode(), page)
                    data, headers = request(server.download, 200)
                    self.assertEqual(data, original)
                    self.assertEqual(headers["Content-Type"], "application/vnd.android.package-archive")
                    empty, headers = request(server.download, 200, "HEAD")
                    self.assertEqual(empty, b"")
                    self.assertEqual(int(headers["Content-Length"]), len(original))
                    for route in ("/", "/ShuishuiCam.apk", "/other/", server.home + "README.md",
                                  server.home + "../.local/update-token.txt", server.home + "?foo"):
                        request(route, 404)
                    for method in ("PUT", "POST", "DELETE"):
                        request(server.download, 501, method)
                    request(server.download, 400, host="other.invalid")
                    apk.write_bytes(b"build in progress")
                    request(server.home, 503)
                    request(server.download, 503)
                    apk.write_bytes(original)
                    with zipfile.ZipFile(apk, "a") as updated:
                        updated.writestr("test_revision", b"test-only")
                    self.assertNotEqual(request(server.home, 200)[0], page)
                    self.assertEqual(request(server.download, 200)[0], apk.read_bytes())
                    self.assertEqual(app.APK.read_bytes(), original)
                finally:
                    server.shutdown()
                    worker.join(timeout=2)
                expiry = threading.Thread(target=server.run_for, args=(.05,), daemon=True)
                expiry.start()
                expiry.join(timeout=2)
                self.assertFalse(expiry.is_alive(), "service did not expire")


if __name__ == "__main__":
    unittest.main(verbosity=2)

import unittest
import xml.etree.ElementTree as ET

import caldav_probe as probe


class DiscoveryTest(unittest.TestCase):
    def test_only_successful_propstat_is_used(self):
        root = ET.fromstring('''<d:multistatus xmlns:d="DAV:"><d:response>
          <d:propstat><d:prop><d:current-user-principal><d:href>/wrong</d:href></d:current-user-principal></d:prop>
          <d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
          <d:propstat><d:prop><d:current-user-principal><d:href>/principal</d:href></d:current-user-principal></d:prop>
          <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>''')
        self.assertEqual(probe.find_href(root, probe.DAV + 'current-user-principal'), '/principal')

    def test_cross_origin_does_not_receive_credentials(self):
        with self.assertRaises(ValueError):
            probe.same_origin('https://example.com/', 'https://evil.example/path')
        self.assertEqual(probe.same_origin('https://example.com/', '/dav/'), 'https://example.com/dav/')


if __name__ == '__main__':
    unittest.main()

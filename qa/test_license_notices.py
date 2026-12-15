"""核对项目许可。第三方组件的许可不参与项目声明匹配。"""
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app/src/main/res"
LICENSE = ROOT / "LICENSE"
APK = ROOT / "app/build/outputs/apk/debug/app-debug.apk"


class LicenseNotices(unittest.TestCase):
    def test_project_license_matches_readme_and_disclaimer(self):
        header = LICENSE.read_text(encoding="utf-8").splitlines()
        self.assertEqual(header[0].strip(), "GNU GENERAL PUBLIC LICENSE")
        self.assertEqual(header[1].strip(), "Version 3, 29 June 2007")
        section = (ROOT / "README.md").read_text(encoding="utf-8").split("## 许可证\n", 1)[1]
        self.assertRegex(section.strip().splitlines()[0], r"\[[^\]]*GPL(?:-| v)3\.0[^\]]*\]\(LICENSE\)")
        doc = ET.parse(RES / "values/strings_manuals.xml").find("string[@name='disclaimer_document']")
        self.assertIsNotNone(doc)
        opening = "".join(doc.itertext()).split(r"\n\n", 1)[0]
        self.assertIn("GPL-3.0", opening)
        self.assertNotIn("Apache", opening)

    @unittest.skipUnless(APK.is_file(), "先构建预览包，再校验随包分发的许可原文")
    def test_preview_contains_unmodified_license(self):
        with ZipFile(APK) as apk:
            self.assertEqual(apk.read("assets/licenses/LICENSE"), LICENSE.read_bytes())

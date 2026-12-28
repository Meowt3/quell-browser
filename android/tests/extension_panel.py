"""Check an unfiltered Android UIAutomator dump of the Quell extension manager.

Usage: python android/tests/extension_panel.py DENSITY_DPI empty.xml installed.xml
Use the effective value from wm density. Only test profiles should be dumped.
"""
import re
import sys
import xml.etree.ElementTree as ET


def check(path, dpi):
    root = ET.parse(path)

    def bounds(label):
        nodes = [node for node in root.iter('node')
                 if node.get('clickable') == 'true' and
                 label in (node.get('text'), node.get('content-desc')) and
                 node.get('class') == 'android.widget.TextView']
        assert len(nodes) == 1, (path, label, len(nodes))
        return tuple(map(int, re.findall(r'-?\d+', nodes[0].get('bounds'))))

    add = bounds('Добавить расширение')
    close = bounds('Закрыть панель')
    scripts = bounds('Пользовательские скрипты')
    install = bounds('Установить по ссылке или ID')
    assert add[2] <= close[0] or close[2] <= add[0], (add, close)
    for rect, dp in [(add, 48), (close, 52), (scripts, 48), (install, 48)]:
        left, top, right, bottom = rect
        assert min(right - left, bottom - top) >= int(dp * dpi / 160), rect
    assert scripts[::2] == install[::2] and scripts[3] < install[1], (scripts, install)
    print(f'{path} OK')


if __name__ == '__main__':
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    for file in sys.argv[2:]:
        check(file, int(sys.argv[1]))

"""Exercise the installed TV home build with D-pad input on an isolated emulator."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time

import uiautomator2
import tv_runtime_helpers as helper


PACKAGE = "app.panda.tv.home"
TABS = ("设置", "搜索", "首页", "直播", *helper.CHANNELS, "我的")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--history", choices=("empty", "present"), required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("This check is only for local Android TV emulators")
    helper.SERIAL = args.serial
    helper.ADB = os.environ.get("PANDA_ADB", "adb")
    os.environ["ADBUTILS_ADB_PATH"] = helper.ADB
    digest = hashlib.sha256(args.apk.read_bytes()).hexdigest().upper()
    assert helper.installed_apk_sha256(PACKAGE) == digest, "Installed build differs from --apk"
    device = uiautomator2.connect(args.serial)
    width, height = device.window_size()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    report = {"serial": args.serial, "apkSha256": digest, "viewport": [width, height],
              "history": args.history, "checks": [], "passed": False}

    def capture(name):
        xml = device.dump_hierarchy(compressed=False)
        (output / f"{name}.xml").write_text(xml, encoding="utf-8")
        with (output / f"{name}.png").open("wb") as shot:
            subprocess.run([helper.ADB, "-s", args.serial, "exec-out", "screencap", "-p"], stdout=shot, check=True)
        return helper.parse_nodes(xml)

    def check(name, condition):
        if not condition:
            raise AssertionError(name)
        report["checks"].append(name)
        print("PASS", name, flush=True)

    def top_row(nodes):
        return [node for node in nodes if node["focusable"] and node["cy"] < height * .15]

    def focused(nodes):
        targets = [node for node in nodes if node["focused"]]
        assert len(targets) == 1, f"Expected one focused control, got {targets}"
        return targets[0]

    def active(nodes, label):
        return [node["text"] for node in top_row(nodes) if node["selected"]] == [label]

    def ready(nodes, label):
        if not active(nodes, label):
            return False
        body = [node for node in nodes if node["cy"] >= height * .15]
        labels = helper.texts(body)
        if label in helper.CHANNELS:
            return labels[:2] == [label, "筛选"] and len([node for node in body if node["focusable"]]) >= 6
        if label == "搜索":
            return any(node["class"] == "android.widget.EditText" for node in body) and helper.has_keypad(body)
        expected = {"设置": "线路与直播", "首页": "首页推荐", "直播": "全部频道", "我的": "收藏"}
        if label == "首页":
            return expected[label] in labels and ("继续观看" if args.history == "present" else "热播剧集") in labels
        return expected[label] in labels

    def check_tab(label, name):
        helper.wait_for(device, lambda nodes: ready(nodes, label), timeout=35)
        time.sleep(.65)
        nodes = capture(name)
        tabs = top_row(nodes)
        assert tuple(node["text"] for node in tabs) == TABS
        assert all(left["cx"] < right["cx"] for left, right in zip(tabs, tabs[1:]))
        assert all(node["bounds"][0] >= width * .05 - 1 and node["bounds"][2] <= width * .95 + 1 for node in tabs)
        assert not {"频道", "Panda"}.intersection(helper.texts(tabs))
        if label == "搜索":
            keypad = [node for node in nodes if node["focusable"] and node["text"] in {"␣", "⌫", "搜索"} and node["cy"] > height / 2]
            check("键盘底行在安全区内", len(keypad) == 3 and all(node["bounds"][3] <= height * .95 + 1 for node in keypad))
        check(name, focused(nodes)["text"] == label and ready(nodes, label))
        return nodes

    def enter_and_return(label):
        helper.key("dpad_down")
        body = helper.dump_nodes(device)
        check(f"{label} 下移进入内容", active(body, label) and focused(body)["cy"] >= height * .15)
        helper.key("dpad_up")
        returned = helper.dump_nodes(device)
        check(f"{label} 上移回原 Tab", active(returned, label) and focused(returned)["text"] == label)

    try:
        helper.run_adb("shell", "am", "force-stop", PACKAGE)
        helper.run_adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/app.panda.tv.ui.MainActivity")
        home = check_tab("首页", "01-home")
        labels = helper.texts(home)
        check("无启动品牌与大图操作", not {"Panda", "播放", "详情"}.intersection(labels) and not any(
            node["description"] in {"上一部推荐", "下一部推荐"} for node in home))
        rows = [label for label in labels if label in {"首页推荐", "继续观看", "热播剧集"}]
        check("首页首屏顺序", rows[:2] == ["首页推荐", "继续观看" if args.history == "present" else "热播剧集"])
        check("首页推荐为多卡片", sum(node["focusable"] and .2 * height < node["cy"] < .58 * height for node in home) >= 3)
        enter_and_return("首页")
        for index, label in enumerate(("搜索", "设置"), 2):
            helper.key("dpad_left")
            check_tab(label, f"{index:02}-{label}")
            enter_and_return(label)
        helper.key("dpad_left")
        check("左边界", focused(helper.dump_nodes(device))["text"] == "设置")
        for index, label in enumerate(TABS[1:], 4):
            helper.key("dpad_right")
            check_tab(label, f"{index:02}-{label}")
            if label not in ("搜索", "首页"):
                enter_and_return(label)
        helper.key("dpad_right")
        check("右边界", focused(helper.dump_nodes(device))["text"] == "我的")
        helper.run_adb("shell", "input", "keyevent", *("21" for _ in range(7)))
        check_tab("首页", "13-rapid-home")
        helper.key("dpad_down")
        first = focused(helper.dump_nodes(device))["childTexts"]
        helper.key("dpad_center")
        helper.wait_for(device, lambda nodes: not active(nodes, "首页") and {"返回", "收藏"} <= set(helper.texts(nodes)), timeout=25)
        capture("14-detail")
        helper.key("back", wait=.6)
        returned = helper.dump_nodes(device)
        check("详情返回原卡片", active(returned, "首页") and focused(returned)["childTexts"] == first)
        if args.history == "present":
            helper.key("dpad_down", wait=.65)
            continued = capture("15-continue")
            check("继续观看进度及下方栏目", "热播剧集" in helper.texts(continued) and any(
                "剩余" in text for text in focused(continued)["childTexts"]))
        helper.key("dpad_down", wait=.65)
        shelves = capture("16-shelves")
        check("下移进入原有栏目", "热播剧集" in helper.texts(shelves) and active(shelves, "首页"))
        report["passed"] = True
    except Exception as error:
        report["error"] = str(error)
        capture("failure")
        raise
    finally:
        (output / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()

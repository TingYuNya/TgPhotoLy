#!/usr/bin/env python3
"""Restore a TgPhotoLy recording from its downloaded binary parts."""

import argparse
import errno
import hashlib
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile


PART_BYTES = 45 * 1024 * 1024
SINGLE_LIMIT = 50_000_000
COPY_BUFFER = 1024 * 1024
PART_NAME = re.compile(r"(.+)\.([0-9a-f]{12})\.part([0-9]+)-of-([1-9][0-9]*)", re.DOTALL)
WINDOWS_RESERVED_NAMES = frozenset({
    "CON", "PRN", "AUX", "NUL",
    *(f"COM{i}" for i in range(1, 10)),
    *(f"LPT{i}" for i in range(1, 10)),
})


class JoinError(Exception):
    pass


def validate_output_name(name):
    if not name or name in {".", ".."}:
        raise JoinError("还原后的文件名无效。请使用 --output 指定安全的输出文件名。")
    if name.endswith((" ", ".")):
        raise JoinError("还原后的文件名不能以空格或点结尾。请使用 --output 指定安全的输出文件名。")
    stem = name.split(".", 1)[0].rstrip(" ").upper()
    if stem in WINDOWS_RESERVED_NAMES:
        raise JoinError("还原后的文件名包含 Windows 保留设备名。请使用 --output 指定安全的输出文件名。")


def parse_part(path, validate_default_output=True):
    match = PART_NAME.fullmatch(path.name)
    if match is None:
        raise JoinError("分片文件名格式不完整。请使用从 Telegram 下载的原名。")
    original_name, checksum, number_text, count_text = match.groups()
    try:
        number, count = int(number_text), int(count_text)
    except ValueError:
        raise JoinError("分片编号无效。请检查下载的文件名。") from None
    width = max(3, len(count_text))
    if original_name in {".", ".."} or count < 2 or not 1 <= number <= count or number_text != f"{number:0{width}d}":
        raise JoinError("分片编号与总片数不符。请检查下载的文件名。")
    if validate_default_output:
        validate_output_name(original_name)
    if not path.is_file():
        raise JoinError(f"找不到分片「{path.name}」。请先下载文件。")
    return original_name, checksum, count_text, count, width


def ordered_parts(directory, original_name, checksum, count_text, count, width):
    for number in range(1, count + 1):
        path = directory / f"{original_name}.{checksum}.part{number:0{width}d}-of-{count_text}"
        if not path.is_file():
            raise JoinError(f"缺少第 {number}/{count} 片「{path.name}」。请下载到与其他分片相同的目录。")
        yield path


def copy_and_verify(parts, stream, count, checksum):
    digest = hashlib.sha256()
    total = 0
    for number, part in enumerate(parts, start=1):
        with part.open("rb") as source:
            size = os.fstat(source.fileno()).st_size
            if not 0 < size <= PART_BYTES or (number < count and size != PART_BYTES):
                raise JoinError(f"第 {number}/{count} 片大小异常。请重新下载这一片。")
            copied = 0
            while True:
                chunk = source.read(COPY_BUFFER)
                if not chunk:
                    break
                copied += len(chunk)
                if copied > size:
                    raise JoinError(f"第 {number}/{count} 片正在变化。请等下载完成后重试。")
                digest.update(chunk)
                stream.write(chunk)
            if copied != size:
                raise JoinError(f"第 {number}/{count} 片读取不完整。请重新下载这一片。")
            total += copied

    if total <= SINGLE_LIMIT:
        raise JoinError("合并后的大小与录音分片格式不符。请检查分片是否来自同一份录音。")
    if digest.hexdigest()[:len(checksum)] != checksum:
        raise JoinError("录音校验失败。分片可能损坏或顺序被改动，请按 Telegram 中的原文件名重新下载。")


def publish(staged, destination):
    if os.name == "nt":
        # On Windows rename fails if the destination already exists.
        os.rename(staged, destination)
        return
    try:
        os.link(staged, destination)
        return
    except OSError as error:
        if error.errno not in {errno.EPERM, errno.ENOSYS, errno.ENOTSUP, errno.EOPNOTSUPP}:
            raise

    # Some removable file systems reject hard links. The exclusive open still prevents overwriting.
    stream = destination.open("xb")
    identity = os.fstat(stream.fileno())
    try:
        with stream, staged.open("rb") as source:
            shutil.copyfileobj(source, stream, COPY_BUFFER)
    except BaseException:
        try:
            if os.path.samestat(identity, destination.lstat()):
                destination.unlink()
        except OSError:
            pass
        raise


def restore(part, destination):
    original_name, checksum, count_text, count, width = parse_part(
        part, validate_default_output=(destination is None)
    )
    if destination is None:
        destination = part.with_name(original_name)
    else:
        validate_output_name(destination.name)
    if os.path.lexists(destination):
        raise FileExistsError(destination)
    if not destination.parent.is_dir():
        raise JoinError("输出目录不存在。请先建立目录或改用已有目录。")

    parts = list(ordered_parts(part.parent, original_name, checksum, count_text, count, width))
    with tempfile.TemporaryDirectory(prefix=".tgphotoly-join-", dir=destination.parent) as work:
        staged = Path(work) / "recording"
        with staged.open("xb") as stream:
            copy_and_verify(parts, stream, count, checksum)
        publish(staged, destination)
    return destination


class ChineseParser(argparse.ArgumentParser):
    def error(self, message):
        self.exit(2, "参数有误。请提供任意一个分片路径，可用 --output 指定新的输出文件。\n")


def main():
    parser = ChineseParser(description="按编号还原 TgPhotoLy 录音分片，并核对文件名中的 SHA-256 前 12 位。")
    parser.add_argument("part", metavar="分片路径", type=Path, help="从 Telegram 下载的任意一片")
    parser.add_argument("--output", metavar="输出文件", type=Path, help="默认在分片目录还原为原名")
    args = parser.parse_args()
    try:
        destination = restore(args.part, args.output)
    except JoinError as error:
        print(error, file=sys.stderr)
    except FileExistsError:
        print("输出文件已存在。请用 --output 选择另一个文件名。", file=sys.stderr)
    except PermissionError:
        print("无法读取分片或写入输出目录。请检查权限后重试。", file=sys.stderr)
    except OSError as error:
        message = "磁盘空间不足。请腾出空间或用 --output 另选目录。" if error.errno == errno.ENOSPC else (
            "读写文件失败。请确认分片均已下载完成，并检查输出目录是否可写。"
        )
        print(message, file=sys.stderr)
    except KeyboardInterrupt:
        print("已取消还原。", file=sys.stderr)
        return 130
    else:
        print(f"校验通过，已还原到「{destination}」。")
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())

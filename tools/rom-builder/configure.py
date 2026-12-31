#!/usr/bin/env python3
"""Apply temporary settings to a dedicated arm64_only Waydroid build tree."""
from pathlib import Path
import re
import sys

PRODUCT = """
# OpenDroid dual-page userspace
PRODUCT_NO_BIONIC_PAGE_SIZE_MACRO := true
PRODUCT_MAX_PAGE_SIZE_SUPPORTED := 16384
PRODUCT_BUILD_VENDOR_BOOT_IMAGE := false
"""
BOARD = """
# OpenDroid uses raw ext4 partitions. The guest shares the host kernel.
BOARD_BOOT_HEADER_VERSION := 4
BOARD_FLASH_BLOCK_SIZE := 16384
TARGET_USERIMAGES_USE_EXT4 := true
TARGET_USERIMAGES_SPARSE_EXT_DISABLED := true
BOARD_SYSTEMIMAGE_FILE_SYSTEM_TYPE := ext4
BOARD_VENDORIMAGE_FILE_SYSTEM_TYPE := ext4
"""


def configure(product, board):
    text = product.read_text()
    if not re.search(r"(?m)^PRODUCT_NAME\s*:?=\s*lineage_waydroid_arm64_only\s*$", text):
        raise ValueError("expected lineage_waydroid_arm64_only")
    # 22.2 inherits this unconditionally, 23.2 has an ANDROID_USE_GAPPS switch.
    text = re.sub(r"(?m)^[ \t]*\$\(call inherit-product,\s*vendor/gapps/arm64/arm64-vendor\.mk\)[ \t]*$",
                  "# Vanilla build", text)
    if "vendor/gapps/" in text:
        raise ValueError("unrecognized GApps inheritance")
    product.write_text(text + PRODUCT)
    board.write_text(board.read_text() + BOARD)


if __name__ == "__main__":
    configure(Path(sys.argv[1]), Path(sys.argv[2]))

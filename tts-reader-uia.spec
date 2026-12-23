# -*- mode: python ; coding: utf-8 -*-
from PyInstaller.utils.hooks import collect_all, collect_dynamic_libs

import os
import uiautomation

datas = []
binaries = []
hiddenimports = [
    # Keep onnxruntime BEFORE winrt so PyInstaller's isolated binary dependency scan
    # loads the modern system msvcp140.dll before winrt's legacy 14.29 msvcp140.dll.
    'onnxruntime',
    'onnxruntime.capi',
    'onnxruntime.capi._pybind_state',
    'onnxruntime.capi.onnxruntime_inference_collection',
    'onnxruntime.capi.onnxruntime_pybind11_state',
    'numpy',
    'PIL.ImageTk',
    'tts_reader.paddle_ocr',
    'tts_reader.highlight_aligner',
]

# Slim ONNX Runtime collection: only required C++ DLLs + core inference capi (no tools/quantization/transformers/sympy)
binaries += collect_dynamic_libs('onnxruntime')

for pkg in ['uiautomation', 'edge_tts', 'winrt']:
    tmp_ret = collect_all(pkg)
    pkg_datas, pkg_binaries, pkg_hidden = tmp_ret[0], tmp_ret[1], tmp_ret[2]
    if pkg == 'winrt':
        # Drop winrt-runtime's legacy VS2019 msvcp140.dll (14.29) which crashes ONNX Runtime (VS2022 14.40+ std::mutex ABI)
        pkg_datas = [entry for entry in pkg_datas if os.path.basename(entry[0]).lower() != 'msvcp140.dll']
        pkg_binaries = [entry for entry in pkg_binaries if os.path.basename(entry[0]).lower() != 'msvcp140.dll']
    datas += pkg_datas
    binaries += pkg_binaries
    hiddenimports += pkg_hidden

# Bundle modern Windows system VC++ runtime DLLs so the single-file EXE works on any Windows 10/11 machine
sys32 = os.path.join(os.environ.get('WINDIR', r'C:\Windows'), 'System32')
for dll_name in ('msvcp140.dll', 'vcruntime140.dll', 'vcruntime140_1.dll'):
    dll_path = os.path.join(sys32, dll_name)
    if os.path.isfile(dll_path):
        binaries.append((dll_path, '.'))

datas += [('assets', 'assets')]

paddle_model_dir = os.path.join('build', 'paddleocr')
if not os.path.isdir(paddle_model_dir):
    raise SystemExit(
        "Missing build/paddleocr models. Run `python scripts/prepare_paddle_models.py` before PyInstaller."
    )
datas += [(paddle_model_dir, 'paddleocr')]

uia_bin_dir = os.path.join(os.path.dirname(uiautomation.__file__), 'bin')
binaries += [
    (os.path.join(uia_bin_dir, 'UIAutomationClient_VC140_X64.dll'), 'uiautomation\\bin'),
    (os.path.join(uia_bin_dir, 'UIAutomationClient_VC140_X86.dll'), 'uiautomation\\bin'),
]


import PyInstaller.building.build_main as _pyi_build_main

_orig_find_binary_dependencies = _pyi_build_main.find_binary_dependencies


def _ordered_find_binary_dependencies(binaries_toc, import_packages, *args, **kwargs):
    # Ensure onnxruntime is imported BEFORE winrt in PyInstaller's isolated scan subprocess
    # so Windows loads modern System32 msvcp140.dll (14.40+) instead of winrt-runtime's 14.29 DLL.
    ort_first = [p for p in import_packages if p == 'onnxruntime' or p.startswith('onnxruntime.')]
    rest = [p for p in import_packages if not (p == 'onnxruntime' or p.startswith('onnxruntime.'))]
    return _orig_find_binary_dependencies(binaries_toc, ort_first + rest, *args, **kwargs)


_pyi_build_main.find_binary_dependencies = _ordered_find_binary_dependencies


a = Analysis(
    ['src\\main.py'],
    pathex=[],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=[
        'pytest',
        'matplotlib',
        'scipy',
        'cv2',
        'torch',
        'sv_ttk',
        'sympy',
        'mpmath',
        'protobuf',
        'flatbuffers',
        'coloredlogs',
        'humanfriendly',
        'IPython',
        'tkinter.test',
        'numpy.testing',
        'onnxruntime.tools',
        'onnxruntime.quantization',
        'onnxruntime.transformers',
        'onnxruntime.training',
    ],
    noarchive=False,
    optimize=0,
)
# Ensure winrt's legacy VS2019 msvcp140.dll (14.29) is never bundled even via transitive dependency scan
a.binaries = [
    entry for entry in a.binaries
    if not (os.path.basename(entry[0]).lower() == 'msvcp140.dll' and 'winrt' in entry[1].lower())
]
a.datas = [
    entry for entry in a.datas
    if not (os.path.basename(entry[0]).lower() == 'msvcp140.dll' and 'winrt' in entry[1].lower())
]
pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name='tts-reader-uia',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    upx_exclude=[
        'onnxruntime.dll',
        'onnxruntime_providers_shared.dll',
        'onnxruntime_pybind11_state.pyd',
        'msvcp140.dll',
        'vcruntime140.dll',
        'vcruntime140_1.dll',
    ],
    runtime_tmpdir=None,
    console=False,
    icon='assets\\icon.ico',
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
)

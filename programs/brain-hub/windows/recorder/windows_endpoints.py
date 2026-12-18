"""Read live Windows default endpoint IDs, independently of PortAudio's snapshot.

COM objects stay on their creating thread. No device/volume/default-setting changes.
"""
from __future__ import annotations

import ctypes
import uuid
from ctypes import wintypes


class GUID(ctypes.Structure):
    _fields_ = [("bytes", ctypes.c_ubyte * 16)]

    @classmethod
    def parse(cls, value):
        return cls.from_buffer_copy(uuid.UUID(value).bytes_le)


class DefaultEndpoints:
    def __init__(self):
        self.ole = ctypes.OleDLL("ole32")
        self.ole.CoInitializeEx.argtypes = [ctypes.c_void_p, wintypes.DWORD]
        self.ole.CoInitializeEx.restype = ctypes.c_long
        # The recorder's main thread is MTA. COM ownership is separate from PortAudio.
        self.ole.CoInitializeEx(None, 0)
        self.ole.CoCreateInstance.argtypes = [ctypes.POINTER(GUID), ctypes.c_void_p,
                                             wintypes.DWORD, ctypes.POINTER(GUID),
                                             ctypes.POINTER(ctypes.c_void_p)]
        self.ole.CoTaskMemFree.argtypes = [ctypes.c_void_p]
        self.pointer = ctypes.c_void_p()
        self.ole.CoCreateInstance(
            ctypes.byref(GUID.parse("BCDE0395-E52F-467C-8E3D-C4579291692E")),
            None, 1,
            ctypes.byref(GUID.parse("A95664D2-9614-4F35-A746-DE8DB63617E6")),
            ctypes.byref(self.pointer),
        )

    @staticmethod
    def call(pointer, index, restype, argtypes, *args):
        table = ctypes.cast(pointer, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
        method = ctypes.WINFUNCTYPE(restype, ctypes.c_void_p, *argtypes)(table[index])
        return method(pointer, *args)

    def _default(self, flow):
        device = ctypes.c_void_p()
        # IMMDeviceEnumerator::GetDefaultAudioEndpoint, eConsole matches PortAudio.
        result = self.call(self.pointer, 4, ctypes.c_long,
                           [ctypes.c_int, ctypes.c_int, ctypes.POINTER(ctypes.c_void_p)],
                           flow, 0, ctypes.byref(device))
        if result == ctypes.c_long(0x80070490).value:  # No endpoint is present.
            return None
        if result < 0:
            raise OSError("GetDefaultAudioEndpoint HRESULT 0x%08X" % (result & 0xffffffff))
        value = ctypes.c_void_p()
        try:
            result = self.call(device, 5, ctypes.c_long,
                               [ctypes.POINTER(ctypes.c_void_p)], ctypes.byref(value))
            if result < 0:
                raise OSError("IMMDevice::GetId HRESULT 0x%08X" % (result & 0xffffffff))
            return ctypes.wstring_at(value)
        finally:
            if value.value:
                self.ole.CoTaskMemFree(value)
            self.call(device, 2, ctypes.c_ulong, [])

    def snapshot(self):
        return self._default(0), self._default(1)

    def close(self):
        if self.pointer.value:
            self.call(self.pointer, 2, ctypes.c_ulong, [])
            self.pointer = ctypes.c_void_p()
            self.ole.CoUninitialize()

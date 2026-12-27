// "Show on the TV", the Windows side: Windows.Graphics.Capture in, H.264 out. The same C functions as
// the Mac's libkslive (desktop/mac/src/main/native/KsLive.h), called from KsLive.kt through JNA.
// Places and sizes are in real pixels from the display's top left corner.
#pragma once
#ifndef NOMINMAX
#define NOMINMAX
#endif
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <cstdint>

#define KS_API extern "C" __declspec(dllexport)

enum KsWhat : int32_t { KsWhatWindow = 0, KsWhatPart = 1, KsWhatWhole = 2, KsWhatSecondScreen = 3 };
enum KsEnd : int32_t { KsEndStopped = 0, KsEndWindowClosed = 1, KsEndNoPermission = 2, KsEndFailed = 3 };

typedef void (*KsFormatCallback)(int64_t session, int32_t width, int32_t height, const uint8_t *sps, int32_t spsLength,
                                 const uint8_t *pps, int32_t ppsLength);
typedef void (*KsFrameCallback)(int64_t session, const uint8_t *annexB, int32_t length, int64_t ptsUs, int32_t key);
typedef void (*KsEndCallback)(int64_t session, int32_t reason);
typedef void (*KsMovedCallback)(int64_t outline, double x, double y, double width, double height);
typedef void (*KsPressedCallback)(int64_t outline);

struct KsArea { double x, y, width, height; };

/// Real pixels in every call, whatever the calling thread was set to.
struct KsRealPixels {
    DPI_AWARENESS_CONTEXT before = SetThreadDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    ~KsRealPixels() { if (before) SetThreadDpiAwarenessContext(before); }
};

/// The size to encode: made smaller to fit 1920 x 1080, never larger; even numbers.
SIZE KsFit(double width, double height);
/// `area` pushed inside a display of this size, on whole pixels.
KsArea KsClamp(KsArea area, double width, double height);
/// The display's rectangle on the desktop; empty when it is gone.
RECT KsDisplay(int64_t display);
/// What the user sees of a window, without its invisible border.
RECT KsWindowRect(HWND window);

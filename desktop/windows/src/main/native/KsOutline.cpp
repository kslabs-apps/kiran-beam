// The orange outline around what the TV shows, and the stop button that stays on screen with it, as on the
// Mac (KsOutline.m). Windows leaves these windows out of every capture. One showing at a time, on its own thread.
#include "KsLive.h"
#include <windowsx.h>
#include <algorithm>
#include <cmath>
#include <functional>
#include <future>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

static const COLORREF kOrange = RGB(255, 130, 26), kDark = RGB(28, 22, 16);
static const double kLeastWidth = 160, kLeastHeight = 90; // as in LiveState.kt
enum { kLeft = 1, kRight = 2, kTop = 4, kBottom = 8 };

static double scale = 1; // of the display the outline is on
static int px(double v) { return (int)std::lround(v * scale); }
static HINSTANCE module() {
    HMODULE m = nullptr;
    GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT, (LPCWSTR)&module, &m);
    return m;
}

/// Which edges a press at `p` drags along, or 0 to move the whole frame (KsEdgesAt on the Mac).
static int edgesAt(POINT p, RECT a) {
    int reach = px(26);
    int l = abs(p.x - a.left), r = abs(p.x - a.right), t = abs(p.y - a.top), b = abs(p.y - a.bottom);
    int x = l <= reach && l <= r ? kLeft : r <= reach ? kRight : 0, y = t <= reach && t <= b ? kTop : b <= reach ? kBottom : 0;
    if (x && y) return x | y;
    if (x && abs(p.y - (a.top + a.bottom) / 2) <= reach) return x;
    if (y && abs(p.x - (a.left + a.right) / 2) <= reach) return y;
    return 0;
}

static RECT dragged(RECT a, int edges, LONG dx, LONG dy, RECT d) {
    LONG w = std::min((LONG)kLeastWidth, d.right - d.left), h = std::min((LONG)kLeastHeight, d.bottom - d.top);
    auto between = [](LONG v, LONG least, LONG most) { return std::max(least, std::min(v, std::max(least, most))); };
    if (!edges) {
        LONG x = between(a.left + dx, d.left, d.right - (a.right - a.left)), y = between(a.top + dy, d.top, d.bottom - (a.bottom - a.top));
        return { x, y, x + a.right - a.left, y + a.bottom - a.top };
    }
    if (edges & kLeft) a.left = between(a.left + dx, d.left, a.right - w);
    if (edges & kRight) a.right = between(a.right + dx, a.left + w, d.right);
    if (edges & kTop) a.top = between(a.top + dy, d.top, a.bottom - h);
    if (edges & kBottom) a.bottom = between(a.bottom + dy, a.top + h, d.bottom);
    return a;
}

struct Outline {
    int64_t number;
    KsWhat what;
    HWND target = nullptr;
    RECT display = {}, area = {}; // on the desktop
    KsMovedCallback moved;
    KsPressedCallback pressed;
    HWND strips[4] = {}, button = nullptr;
    std::wstring title;
    bool buttonMoved = false;
    int edges = 0;
    POINT from = {};
    RECT before = {};
};
static Outline *current;
static HWND door; // takes the calls of other threads

static HFONT font() { return CreateFontW(-px(14), 0, 0, 0, FW_SEMIBOLD, 0, 0, 0, DEFAULT_CHARSET, 0, 0, CLEARTYPE_QUALITY, 0, L"Segoe UI"); }

static void place() {
    Outline &o = *current;
    bool part = o.what == KsWhatPart, whole = o.what == KsWhatWhole || o.what == KsWhatSecondScreen;
    bool there = o.what != KsWhatWindow || (IsWindow(o.target) && IsWindowVisible(o.target) && !IsIconic(o.target));
    if (o.what == KsWhatWindow && there) {
        o.area = KsWindowRect(o.target);
        MONITORINFO m = { sizeof(m) };
        if (GetMonitorInfoW(MonitorFromWindow(o.target, MONITOR_DEFAULTTONEAREST), &m)) o.display = m.rcMonitor;
    }
    scale = GetDpiForWindow(o.strips[0]) / 96.0;
    int t = px(part ? 12 : 4);
    RECT r = o.area;
    InflateRect(&r, t, t);
    IntersectRect(&r, &r, &o.display); // at the display's edge the line moves inside
    RECT s[4] = { { r.left, r.top, r.right, r.top + t }, { r.left, r.bottom - t, r.right, r.bottom },
                  { r.left, r.top + t, r.left + t, r.bottom - t }, { r.right - t, r.top + t, r.right, r.bottom - t } };
    // A window's outline lies just above that window, so other windows cover both.
    HWND above = o.what == KsWhatWindow && there ? GetWindow(o.target, GW_HWNDPREV) : nullptr;
    for (int i = 0; i < 4 && above; i++) if (above == o.strips[i]) { above = nullptr; break; }
    bool order = o.what != KsWhatWindow || above;
    for (int i = 0; i < 4; i++) {
        if (o.what == KsWhatSecondScreen || !there) { ShowWindow(o.strips[i], SW_HIDE); continue; }
        SetWindowPos(o.strips[i], o.what == KsWhatWindow ? (above ? above : HWND_TOP) : HWND_TOPMOST, s[i].left, s[i].top, s[i].right - s[i].left,
                     s[i].bottom - s[i].top, SWP_NOACTIVATE | SWP_SHOWWINDOW | (order ? 0 : SWP_NOZORDER));
        if (part) InvalidateRect(o.strips[i], nullptr, FALSE);
    }
    if (!o.button || o.buttonMoved) return;
    HDC dc = GetDC(o.button);
    HFONT f = font();
    auto old = SelectObject(dc, f);
    SIZE text = {};
    GetTextExtentPoint32W(dc, o.title.c_str(), (int)o.title.size(), &text);
    SelectObject(dc, old);
    DeleteObject(f);
    ReleaseDC(o.button, dc);
    LONG w = text.cx + px(38), h = px(34), gap = px(18), x, y;
    if (whole || !there) {
        x = (o.display.left + o.display.right - w) / 2;
        y = o.display.top + px(8);
    } else {
        x = std::clamp(o.area.right - w, o.display.left, std::max(o.display.left, o.display.right - w));
        y = o.area.top - gap - h;
        if (y < o.display.top) y = o.area.top + gap;
        y = std::clamp(y, o.display.top, std::max(o.display.top, o.display.bottom - h));
    }
    RECT now;
    GetWindowRect(o.button, &now);
    if (now.left != x || now.top != y || now.right - now.left != w || now.bottom - now.top != h || !IsWindowVisible(o.button))
        SetWindowPos(o.button, HWND_TOPMOST, x, y, w, h, SWP_NOACTIVATE | SWP_SHOWWINDOW);
}

static void paintStrip(HWND w) {
    PAINTSTRUCT ps;
    HDC dc = BeginPaint(w, &ps);
    RECT c;
    GetClientRect(w, &c);
    HBRUSH orange = CreateSolidBrush(kOrange);
    if (!current || current->what != KsWhatPart) {
        FillRect(dc, &c, orange);
    } else {
        HBRUSH dark = CreateSolidBrush(kDark);
        FillRect(dc, &c, dark);
        DeleteObject(dark);
        bool level = c.right >= c.bottom;
        LONG length = level ? c.right : c.bottom, thick = level ? c.bottom : c.right, line = px(4), handle = px(26);
        auto fill = [&](LONG a, LONG b, LONG side) {
            RECT r = level ? RECT{ a, side, b, thick - side } : RECT{ side, a, thick - side, b };
            FillRect(dc, &r, orange);
        };
        for (LONG at = 0; at < length; at += px(20)) fill(at, std::min(at + px(12), length), (thick - line) / 2);
        LONG corner = level ? handle : handle - thick; // the other strip has the rest of the corner
        fill(0, corner, 0);
        fill(length - corner, length, 0);
        fill((length - handle) / 2, (length + handle) / 2, 0);
    }
    DeleteObject(orange);
    EndPaint(w, &ps);
}

static LRESULT CALLBACK stripProc(HWND w, UINT m, WPARAM a, LPARAM b) {
    Outline *o = current;
    bool part = o && o->what == KsWhatPart;
    POINT p;
    switch (m) {
    case WM_NCHITTEST: return part ? HTCLIENT : HTTRANSPARENT;
    case WM_MOUSEACTIVATE: return MA_NOACTIVATE;
    case WM_PAINT: paintStrip(w); return 0;
    case WM_SETCURSOR: {
        if (!part) break;
        GetCursorPos(&p);
        int e = edgesAt(p, o->area);
        LPCWSTR c = !e ? IDC_SIZEALL : e == kLeft || e == kRight ? IDC_SIZEWE : e == kTop || e == kBottom ? IDC_SIZENS
                    : e == (kLeft | kTop) || e == (kRight | kBottom) ? IDC_SIZENWSE : IDC_SIZENESW;
        SetCursor(LoadCursorW(nullptr, c));
        return TRUE;
    }
    case WM_LBUTTONDOWN:
        if (!part) break;
        GetCursorPos(&o->from);
        o->before = o->area;
        o->edges = edgesAt(o->from, o->area);
        SetCapture(w);
        return 0;
    case WM_MOUSEMOVE:
        if (!part || GetCapture() != w) break;
        GetCursorPos(&p);
        o->area = dragged(o->before, o->edges, p.x - o->from.x, p.y - o->from.y, o->display);
        place();
        o->moved(o->number, o->area.left - o->display.left, o->area.top - o->display.top, o->area.right - o->area.left, o->area.bottom - o->area.top);
        return 0;
    case WM_LBUTTONUP: if (GetCapture() == w) ReleaseCapture(); return 0;
    }
    return DefWindowProcW(w, m, a, b);
}

static LRESULT CALLBACK buttonProc(HWND w, UINT m, WPARAM a, LPARAM b) {
    switch (m) {
    case WM_MOUSEACTIVATE: return MA_NOACTIVATE;
    case WM_NCHITTEST: { // the dots drag it, the rest is the button
        POINT p = { GET_X_LPARAM(b), GET_Y_LPARAM(b) };
        ScreenToClient(w, &p);
        return p.x < px(22) ? HTCAPTION : HTCLIENT;
    }
    case WM_EXITSIZEMOVE: if (current) current->buttonMoved = true; return 0;
    case WM_SETCURSOR: if (LOWORD(b) == HTCLIENT) { SetCursor(LoadCursorW(nullptr, IDC_HAND)); return TRUE; } break;
    case WM_LBUTTONUP: if (current) current->pressed(current->number); return 0;
    case WM_PAINT: {
        PAINTSTRUCT ps;
        HDC dc = BeginPaint(w, &ps);
        RECT c;
        GetClientRect(w, &c);
        HBRUSH orange = CreateSolidBrush(kOrange), dark = CreateSolidBrush(kDark);
        FillRect(dc, &c, orange);
        for (int i = 0; i < 6; i++) {
            LONG x = px(9 + 5 * (i % 2)), y = c.bottom / 2 + px(-6.5 + 5 * (i / 2)), d = std::max(2, px(3));
            RECT dot = { x, y, x + d, y + d };
            FillRect(dc, &dot, dark);
        }
        HFONT f = font();
        auto old = SelectObject(dc, f);
        SetBkMode(dc, TRANSPARENT);
        SetTextColor(dc, RGB(20, 14, 8));
        c.left = px(24);
        if (current) DrawTextW(dc, current->title.c_str(), -1, &c, DT_VCENTER | DT_SINGLELINE | DT_NOPREFIX);
        SelectObject(dc, old);
        DeleteObject(f);
        DeleteObject(orange);
        DeleteObject(dark);
        EndPaint(w, &ps);
        return 0;
    }
    }
    return DefWindowProcW(w, m, a, b);
}

static HWND make(LPCWSTR kind, const wchar_t *title) {
    HWND w = CreateWindowExW(WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE | WS_EX_TOPMOST | WS_EX_LAYERED, kind, title, WS_POPUP, 0, 0, 1, 1, nullptr, nullptr, module(), nullptr);
    SetLayeredWindowAttributes(w, 0, 255, LWA_ALPHA);
    SetWindowDisplayAffinity(w, WDA_EXCLUDEFROMCAPTURE);
    return w;
}

static void closeCurrent() {
    if (!current) return;
    KillTimer(door, 1);
    for (HWND s : current->strips) DestroyWindow(s);
    if (current->button) DestroyWindow(current->button);
    delete current;
    current = nullptr;
}

static LRESULT CALLBACK doorProc(HWND w, UINT m, WPARAM a, LPARAM b) {
    if (m == WM_APP) { std::unique_ptr<std::function<void()>> f((std::function<void()> *)b); (*f)(); return 0; }
    if (m == WM_TIMER && current) { place(); return 0; }
    return DefWindowProcW(w, m, a, b);
}

static void onThread(std::function<void()> f) {
    static std::once_flag once;
    std::call_once(once, [] {
        std::promise<void> ready;
        std::thread([&ready] {
            SetThreadDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
            auto kind = [](LPCWSTR name, WNDPROC proc) {
                WNDCLASSW c = {};
                c.lpfnWndProc = proc;
                c.hInstance = module();
                c.lpszClassName = name;
                RegisterClassW(&c);
            };
            kind(L"KsBeamStrip", stripProc);
            kind(L"KsBeamStop", buttonProc);
            kind(L"KsBeamDoor", doorProc);
            door = CreateWindowExW(0, L"KsBeamDoor", L"", 0, 0, 0, 0, 0, HWND_MESSAGE, nullptr, module(), nullptr);
            ready.set_value();
            MSG m;
            while (GetMessageW(&m, nullptr, 0, 0) > 0) { TranslateMessage(&m); DispatchMessageW(&m); }
        }).detach();
        ready.get_future().wait();
    });
    auto held = new std::function<void()>(std::move(f));
    if (!PostMessageW(door, WM_APP, 0, (LPARAM)held)) delete held;
}

KS_API void ks_outline_show(int64_t number, int32_t what, int64_t target, double x, double y, double width, double height,
                            KsMovedCallback moved, KsPressedCallback pressed) {
    onThread([=] {
        closeCurrent();
        auto o = new Outline{ number, (KsWhat)what };
        o->moved = moved;
        o->pressed = pressed;
        if (what == KsWhatWindow) o->target = (HWND)(intptr_t)target;
        o->display = KsDisplay(what == KsWhatPart || what == KsWhatWhole ? target : (int64_t)(intptr_t)MonitorFromPoint({ 0, 0 }, MONITOR_DEFAULTTOPRIMARY));
        o->area = o->display;
        if (what == KsWhatPart) {
            LONG l = o->display.left + std::lround(x), t = o->display.top + std::lround(y);
            o->area = { l, t, l + std::lround(width), t + std::lround(height) };
        }
        current = o;
        for (auto &s : o->strips) s = make(L"KsBeamStrip", L"");
        for (auto s : o->strips) SetWindowPos(s, HWND_TOPMOST, o->area.left, o->area.top, 1, 1, SWP_NOACTIVATE);
        place();
        if (what == KsWhatWindow) SetTimer(door, 1, 33, nullptr);
    });
}
KS_API void ks_outline_move(int64_t number, double x, double y, double width, double height) {
    onThread([=] {
        if (!current || current->number != number || current->what != KsWhatPart || (current->strips[0] && GetCapture())) return;
        LONG l = current->display.left + std::lround(x), t = current->display.top + std::lround(y);
        current->area = { l, t, l + std::lround(width), t + std::lround(height) };
        place();
    });
}
KS_API void ks_outline_stop_button(int64_t number, const char *title) {
    int n = MultiByteToWideChar(CP_UTF8, 0, title, -1, nullptr, 0);
    std::wstring wide(n, 0);
    MultiByteToWideChar(CP_UTF8, 0, title, -1, wide.data(), n);
    wide.resize(n > 0 ? n - 1 : 0);
    onThread([=] {
        if (!current || current->number != number) return;
        current->title = wide;
        if (!current->button) current->button = make(L"KsBeamStop", wide.c_str());
        place();
        InvalidateRect(current->button, nullptr, FALSE);
    });
}
KS_API void ks_outline_close(int64_t number) { onThread([=] { if (current && current->number == number) closeCurrent(); }); }

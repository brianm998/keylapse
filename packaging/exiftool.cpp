// Preserve the original quoted argument tail, stdin and stdout (including -stay_open).
#include <windows.h>
#include <string>
#include <cwchar>

int wmain() {
    wchar_t path[32768];
    DWORD length = GetModuleFileNameW(nullptr, path, 32768);
    if (!length || length >= 32768) return 1;
    std::wstring base(path, length);
    base.resize(base.find_last_of(L'\\') + 1);
    base += L"exiftool_files\\";
    std::wstring perl = base + L"perl\\bin\\perl.exe";
    const wchar_t *tail = GetCommandLineW();
    bool quoted = false;
    while (*tail && (quoted || (*tail != L' ' && *tail != L'\t'))) {
        if (*tail == L'"') quoted = !quoted;
        ++tail;
    }
    std::wstring cmd = L"\"" + perl + L"\" \"" + base + L"exiftool\"" + tail;
    STARTUPINFOW startup = {};
    startup.cb = sizeof(startup);
    PROCESS_INFORMATION process = {};
    if (!CreateProcessW(perl.c_str(), cmd.data(), nullptr, nullptr, TRUE, 0,
                        nullptr, nullptr, &startup, &process)) return 1;
    CloseHandle(process.hThread);
    WaitForSingleObject(process.hProcess, INFINITE);
    DWORD code = 1;
    GetExitCodeProcess(process.hProcess, &code);
    CloseHandle(process.hProcess);
    return code;
}

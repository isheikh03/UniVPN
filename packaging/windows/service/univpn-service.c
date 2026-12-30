/*
 * Lets an account use the parts of UniVPN that need administrator rights, after an administrator has allowed it once.
 *
 * UniVPN adds a service with this program for the account (HelperService.kt). Only that account can start it. The service starts
 * UniVPN.exe from the folder above this one, with one fixed option and two numbers: the port where the account's UniVPN waits, and
 * its process number. UniVPN.exe checks both, and every order that it gets. This program itself decides nothing and reads nothing.
 *
 *     univpn-service.exe vpn | block     as a service: the tunnel of a company VPN, or the kill switch
 *     univpn-service.exe remove          removes all services of UniVPN, when it is uninstalled
 */
#include <windows.h>
#include <wchar.h>

#define PATH_ROOM 1024
static const wchar_t *option;
static HANDLE job;

/* Adds the text, or fails when it doesn't fit. */
static BOOL add(wchar_t *all, const wchar_t *more) {
    if (wcslen(all) + wcslen(more) >= PATH_ROOM) return FALSE;
    wcscat(all, more);
    return TRUE;
}

/* The folder of UniVPN, with \ at the end. */
static BOOL home(wchar_t *path) {
    DWORD size = GetModuleFileNameW(NULL, path, PATH_ROOM);
    if (size == 0 || size >= PATH_ROOM) return FALSE;
    for (int i = 0; i < 2; i++) {
        wchar_t *end = wcsrchr(path, L'\\');
        if (!end) return FALSE;
        *end = 0;
    }
    return add(path, L"\\");
}

static BOOL is_number(const wchar_t *text) {
    size_t size = wcslen(text);
    return size > 0 && size <= 10 && wcsspn(text, L"0123456789") == size;
}

static DWORD WINAPI on_order(DWORD order, DWORD type, void *data, void *context) {
    (void) type; (void) data; (void) context;
    if (order == SERVICE_CONTROL_STOP) TerminateJobObject(job, ERROR_PROCESS_ABORTED);
    return order == SERVICE_CONTROL_STOP || order == SERVICE_CONTROL_INTERROGATE ? NO_ERROR : ERROR_CALL_NOT_IMPLEMENTED;
}

static void tell(SERVICE_STATUS_HANDLE service, DWORD state, DWORD error, DWORD own) {
    SERVICE_STATUS status = { SERVICE_WIN32_OWN_PROCESS, state, state == SERVICE_RUNNING ? SERVICE_ACCEPT_STOP : 0, own ? ERROR_SERVICE_SPECIFIC_ERROR : error, own, 0,
                              state == SERVICE_START_PENDING ? 10000 : 0 };
    SetServiceStatus(service, &status);
}

/* Returns an error of Windows. When UniVPN.exe did run, own is its result. */
static DWORD run(SERVICE_STATUS_HANDLE service, const wchar_t *port, const wchar_t *owner, DWORD *own) {
    wchar_t folder[PATH_ROOM], program[PATH_ROOM], line[PATH_ROOM] = L"\"";
    if (!home(folder)) return ERROR_BAD_PATHNAME;
    wcscpy(program, folder);
    if (!add(program, L"UniVPN.exe") || !add(line, program) || !add(line, L"\" ") || !add(line, option) || !add(line, L" ") || !add(line, port) || !add(line, L" ")
        || !add(line, owner) || !add(line, L" service")) return ERROR_BAD_PATHNAME;

    /* Everything that UniVPN.exe starts ends with this service. */
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits = { 0 };
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, &limits, sizeof limits)) return GetLastError();
    STARTUPINFOW start = { .cb = sizeof start };
    PROCESS_INFORMATION process;
    if (!CreateProcessW(program, line, NULL, NULL, FALSE, CREATE_SUSPENDED | CREATE_NO_WINDOW, NULL, folder, &start, &process)) return GetLastError();
    DWORD error = AssignProcessToJobObject(job, process.hProcess) ? NO_ERROR : GetLastError();
    if (error) TerminateProcess(process.hProcess, error);
    else {
        ResumeThread(process.hThread);
        tell(service, SERVICE_RUNNING, NO_ERROR, 0);
        WaitForSingleObject(process.hProcess, INFINITE);
        GetExitCodeProcess(process.hProcess, own);
    }
    CloseHandle(process.hThread);
    CloseHandle(process.hProcess);
    return error;
}

/* What follows the name of the service are the values that UniVPN gave when it started it. */
static void WINAPI serve(DWORD count, wchar_t **values) {
    SERVICE_STATUS_HANDLE service = RegisterServiceCtrlHandlerExW(L"", on_order, NULL);
    if (!service) return;
    tell(service, SERVICE_START_PENDING, NO_ERROR, 0);
    DWORD own = 0, error = ERROR_INVALID_PARAMETER;
    if (count == 3 && is_number(values[1]) && is_number(values[2])) error = run(service, values[1], values[2], &own);
    TerminateJobObject(job, 0);
    tell(service, SERVICE_STOPPED, error, own);
}

/* Only services that UniVPN itself has added: they have its name, and its helpers run a program from its folder. */
static BOOL is_own(SC_HANDLE service, const wchar_t *name, const wchar_t *folder) {
    static BYTE data[8192];
    DWORD size;
    if (wcsncmp(name, L"WireGuardTunnel$UniVPN-", 23) == 0) return TRUE; /* Its program can be that of an installed WireGuard. */
    if (wcsncmp(name, L"UniVPN-", 7) != 0) return FALSE;
    if (!QueryServiceConfigW(service, (QUERY_SERVICE_CONFIGW *) data, sizeof data, &size)) return FALSE;
    const wchar_t *command = ((QUERY_SERVICE_CONFIGW *) data)->lpBinaryPathName;
    return command && command[0] == L'"' && _wcsnicmp(command + 1, folder, wcslen(folder)) == 0;
}

static int remove_all(void) {
    wchar_t folder[PATH_ROOM];
    SC_HANDLE manager = home(folder) ? OpenSCManagerW(NULL, NULL, SC_MANAGER_CONNECT | SC_MANAGER_ENUMERATE_SERVICE) : NULL;
    if (!manager) return 1;
    DWORD size = 0, count = 0, next = 0;
    EnumServicesStatusExW(manager, SC_ENUM_PROCESS_INFO, SERVICE_WIN32, SERVICE_STATE_ALL, NULL, 0, &size, &count, &next, NULL);
    size += 65536;
    next = 0;
    ENUM_SERVICE_STATUS_PROCESSW *all = HeapAlloc(GetProcessHeap(), 0, size);
    if (!all || !EnumServicesStatusExW(manager, SC_ENUM_PROCESS_INFO, SERVICE_WIN32, SERVICE_STATE_ALL, (BYTE *) all, size, &size, &count, &next, NULL)) return 1;
    for (DWORD i = 0; i < count; i++) {
        SC_HANDLE service = OpenServiceW(manager, all[i].lpServiceName, SERVICE_QUERY_CONFIG | SERVICE_STOP | DELETE);
        if (!service) continue;
        if (is_own(service, all[i].lpServiceName, folder)) {
            SERVICE_STATUS status;
            ControlService(service, SERVICE_CONTROL_STOP, &status);
            DeleteService(service);
        }
        CloseServiceHandle(service);
    }
    CloseServiceHandle(manager);
    return 0;
}

/* Without a console: Windows would show an empty one for a moment while UniVPN is uninstalled. */
int WINAPI wWinMain(HINSTANCE self, HINSTANCE none, wchar_t *line, int show) {
    (void) self; (void) none; (void) show;
    /* Libraries only from the folder of Windows. */
    SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (wcscmp(line, L"remove") == 0) return remove_all();
    if (wcscmp(line, L"vpn") == 0) option = L"--run-company-vpn";
    else if (wcscmp(line, L"block") == 0) option = L"--run-kill-switch";
    else return ERROR_INVALID_PARAMETER;
    job = CreateJobObjectW(NULL, NULL);
    if (!job) return (int) GetLastError();
    SERVICE_TABLE_ENTRYW services[] = { { L"", serve }, { NULL, NULL } };
    return StartServiceCtrlDispatcherW(services) ? 0 : (int) GetLastError();
}

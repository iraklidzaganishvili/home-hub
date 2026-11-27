use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Action {
    Shutdown,
    Restart,
    Sleep,
    Lock,
    ScreenOff,
}

#[derive(Deserialize)]
pub struct Request {
    pub action: Action,
    #[serde(default)]
    pub dry_run: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Serialize)]
pub enum Operation {
    Shutdown([&'static str; 3]),
    Suspend,
    LockWorkStation,
    MonitorPowerOff,
}

fn operation(action: Action) -> Operation {
    match action {
        Action::Shutdown => Operation::Shutdown(["/s", "/t", "0"]),
        Action::Restart => Operation::Shutdown(["/r", "/t", "0"]),
        Action::Sleep => Operation::Suspend,
        Action::Lock => Operation::LockWorkStation,
        Action::ScreenOff => Operation::MonitorPowerOff,
    }
}

pub fn dispatch<E>(
    request: Request,
    force_dry_run: bool,
    execute: impl FnOnce(&Operation) -> Result<(), E>,
) -> Result<Operation, E> {
    let operation = operation(request.action);
    if !force_dry_run && !request.dry_run {
        execute(&operation)?;
    }
    Ok(operation)
}

#[cfg(windows)]
pub fn execute(operation: &Operation) -> std::io::Result<()> {
    use std::io;
    use std::os::windows::process::CommandExt;
    use std::{path::PathBuf, process::Command};
    use windows::Win32::{
        Foundation::{LPARAM, WPARAM},
        System::Shutdown::LockWorkStation,
        UI::WindowsAndMessaging::{HWND_BROADCAST, PostMessageW, SC_MONITORPOWER, WM_SYSCOMMAND},
    };
    match operation {
        Operation::Shutdown(args) => {
            let system = std::env::var_os("SystemRoot")
                .ok_or_else(|| io::Error::other("SystemRoot is missing"))?;
            let status = Command::new(PathBuf::from(system).join("System32/shutdown.exe"))
                .args(args)
                .creation_flags(0x0800_0000) // CREATE_NO_WINDOW
                .status()?;
            if !status.success() {
                return Err(io::Error::other(format!(
                    "shutdown.exe exited with {status}"
                )));
            }
        }
        Operation::Suspend => suspend()?,
        Operation::LockWorkStation => unsafe { LockWorkStation() }?,
        Operation::MonitorPowerOff => unsafe {
            PostMessageW(
                HWND_BROADCAST,
                WM_SYSCOMMAND,
                WPARAM(SC_MONITORPOWER as usize),
                LPARAM(2),
            )?
        },
    }
    Ok(())
}

#[cfg(windows)]
fn suspend() -> std::io::Result<()> {
    use std::{
        io,
        mem::size_of,
        os::windows::io::{FromRawHandle, OwnedHandle},
        sync::Mutex,
    };
    use windows::{
        Win32::{
            Foundation::{ERROR_NOT_ALL_ASSIGNED, GetLastError, HANDLE, LUID},
            Security::{
                AdjustTokenPrivileges, LUID_AND_ATTRIBUTES, LookupPrivilegeValueW,
                SE_PRIVILEGE_ENABLED, SE_SHUTDOWN_NAME, TOKEN_ADJUST_PRIVILEGES, TOKEN_PRIVILEGES,
                TOKEN_QUERY,
            },
            System::{
                Power::SetSuspendState,
                Threading::{GetCurrentProcess, OpenProcessToken},
            },
        },
        core::PCWSTR,
    };
    static SUSPEND: Mutex<()> = Mutex::new(());
    let _guard = SUSPEND
        .lock()
        .map_err(|_| io::Error::other("sleep lock is poisoned"))?;
    unsafe {
        let mut token = HANDLE::default();
        OpenProcessToken(
            GetCurrentProcess(),
            TOKEN_QUERY | TOKEN_ADJUST_PRIVILEGES,
            &mut token,
        )?;
        let _token = OwnedHandle::from_raw_handle(token.0);
        let mut luid = LUID::default();
        LookupPrivilegeValueW(PCWSTR::null(), SE_SHUTDOWN_NAME, &mut luid)?;
        let requested = TOKEN_PRIVILEGES {
            PrivilegeCount: 1,
            Privileges: [LUID_AND_ATTRIBUTES {
                Luid: luid,
                Attributes: SE_PRIVILEGE_ENABLED,
            }],
        };
        let mut previous = TOKEN_PRIVILEGES::default();
        let mut written = 0;
        AdjustTokenPrivileges(
            token,
            false,
            Some(&requested),
            size_of::<TOKEN_PRIVILEGES>() as u32,
            Some(&mut previous),
            Some(&mut written),
        )?;
        if GetLastError() == ERROR_NOT_ALL_ASSIGNED {
            return Err(io::Error::from_raw_os_error(
                ERROR_NOT_ALL_ASSIGNED.0 as i32,
            ));
        }
        let result = if SetSuspendState(false, false, false).as_bool() {
            Ok(())
        } else {
            Err(io::Error::last_os_error())
        };
        let restore = AdjustTokenPrivileges(token, false, Some(&previous), 0, None, None);
        result.and(restore.map_err(Into::into))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn maps_power_commands_and_never_executes_in_dry_run() {
        let cases = [
            (Action::Shutdown, Operation::Shutdown(["/s", "/t", "0"])),
            (Action::Restart, Operation::Shutdown(["/r", "/t", "0"])),
            (Action::Sleep, Operation::Suspend),
            (Action::Lock, Operation::LockWorkStation),
            (Action::ScreenOff, Operation::MonitorPowerOff),
        ];
        for (action, expected) in cases {
            for (dry_run, force_dry_run) in [(true, false), (false, true)] {
                let result = dispatch(Request { action, dry_run }, force_dry_run, |_| {
                    Err("must not execute")
                });
                assert_eq!(result, Ok(expected));
            }
        }
    }
}

use std::{
    ffi::c_void,
    sync::{
        atomic::{AtomicU32, Ordering},
        mpsc,
    },
    thread,
};

use windows::{
    Win32::{
        Foundation::HANDLE,
        System::{Power::*, RemoteDesktop::*},
        UI::WindowsAndMessaging::{DEVICE_NOTIFY_CALLBACK, PBT_POWERSETTINGCHANGE},
    },
    core::{GUID, PWSTR},
};

use crate::{desktop, server::log};

const SESSION_DISPLAY_STATUS: GUID = GUID::from_u128(0x2b84c20e_ad23_4ddf_93db_05ffbd7efca5);
static DISPLAY_STATE: AtomicU32 = AtomicU32::new(u32::MAX);

pub struct Notifications(HPOWERNOTIFY);

impl Notifications {
    pub fn register() -> Option<Self> {
        let mut handle = std::ptr::null_mut();
        let subscription = DEVICE_NOTIFY_SUBSCRIBE_PARAMETERS {
            Callback: Some(display_changed),
            Context: std::ptr::null_mut(),
        };
        let result = unsafe {
            PowerSettingRegisterNotification(
                &SESSION_DISPLAY_STATUS,
                DEVICE_NOTIFY_CALLBACK,
                HANDLE((&raw const subscription).cast_mut().cast()),
                &mut handle,
            )
        };
        match result.ok() {
            Ok(()) => Some(Self(HPOWERNOTIFY(handle as isize))),
            Err(error) => {
                log(&format!("Could not monitor display power: {error}"));
                None
            }
        }
    }
}

impl Drop for Notifications {
    fn drop(&mut self) {
        let _ = unsafe { PowerSettingUnregisterNotification(self.0) };
    }
}

unsafe extern "system" fn display_changed(
    _context: *const c_void,
    kind: u32,
    setting: *const c_void,
) -> u32 {
    if kind == PBT_POWERSETTINGCHANGE && !setting.is_null() {
        let setting = setting.cast::<POWERBROADCAST_SETTING>();
        if unsafe { (*setting).DataLength } == size_of::<u32>() as u32 {
            let state = unsafe { (&raw const (*setting).Data).cast::<u32>().read_unaligned() };
            DISPLAY_STATE.store(state, Ordering::Relaxed);
        }
    }
    0
}

pub fn is_off() -> bool {
    DISPLAY_STATE.load(Ordering::Relaxed) == 0
}

pub fn is_locked() -> bool {
    unsafe {
        let mut buffer = PWSTR::null();
        let mut size = 0;
        if WTSQuerySessionInformationW(
            HANDLE::default(),
            WTS_CURRENT_SESSION,
            WTSSessionInfoEx,
            &mut buffer,
            &mut size,
        )
        .is_err()
        {
            return false;
        }
        let locked = if size as usize >= size_of::<WTSINFOEXW>() && !buffer.is_null() {
            let info = &*buffer.0.cast::<WTSINFOEXW>();
            info.Level == 1
                && info.Data.WTSInfoExLevel1.SessionFlags == WTS_SESSIONSTATE_LOCK as i32
        } else {
            false
        };
        WTSFreeMemory(buffer.0.cast());
        locked
    }
}

pub struct Wake(mpsc::Sender<()>);

impl Wake {
    pub fn start() -> Self {
        let (commands, receiver) = mpsc::channel();
        // The execution state belongs to a Windows thread. Tokio can migrate
        // the socket future between threads, so set and clear it on this one.
        let worker = thread::Builder::new()
            .name("display-wake".into())
            .spawn(move || {
                unsafe {
                    if SetThreadExecutionState(
                        ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED | ES_CONTINUOUS,
                    )
                    .0 == 0
                    {
                        log("Windows rejected the display wake request");
                    }
                }
                while receiver.recv().is_ok() {
                    desktop::wake_cursor();
                }
                unsafe { SetThreadExecutionState(ES_CONTINUOUS) };
            });
        if let Err(error) = worker {
            log(&format!("Could not start display wake thread: {error}"));
        }
        Self(commands)
    }

    pub fn nudge(&self) {
        let _ = self.0.send(());
    }
}

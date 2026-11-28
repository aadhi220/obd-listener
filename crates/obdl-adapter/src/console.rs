//! Console helpers for the CLI: ANSI escapes on Windows consoles and Ctrl+C as a stop request.

use std::sync::atomic::{AtomicBool, Ordering};

static INTERRUPTED: AtomicBool = AtomicBool::new(false);

/// True once Ctrl+C was pressed after `catch_ctrl_c`.
pub fn interrupted() -> bool {
    INTERRUPTED.load(Ordering::SeqCst)
}

#[cfg(windows)]
mod imp {
    use super::INTERRUPTED;
    use std::sync::atomic::Ordering;
    use windows_sys::core::BOOL;
    use windows_sys::Win32::System::Console::{
        GetConsoleMode, GetStdHandle, SetConsoleCtrlHandler, SetConsoleMode, CTRL_BREAK_EVENT, CTRL_C_EVENT,
        ENABLE_VIRTUAL_TERMINAL_PROCESSING, STD_OUTPUT_HANDLE,
    };

    unsafe extern "system" fn handler(kind: u32) -> BOOL {
        if kind == CTRL_C_EVENT || kind == CTRL_BREAK_EVENT {
            INTERRUPTED.store(true, Ordering::SeqCst);
            return 1;
        }
        0
    }

    pub fn catch_ctrl_c() {
        unsafe {
            SetConsoleCtrlHandler(Some(handler), 1);
        }
    }

    pub fn enable_ansi() {
        unsafe {
            let h = GetStdHandle(STD_OUTPUT_HANDLE);
            let mut mode = 0u32;
            if GetConsoleMode(h, &mut mode) != 0 {
                SetConsoleMode(h, mode | ENABLE_VIRTUAL_TERMINAL_PROCESSING);
            }
        }
    }
}

#[cfg(not(windows))]
mod imp {
    pub fn catch_ctrl_c() {}
    pub fn enable_ansi() {}
}

/// From now on Ctrl+C sets `interrupted()` instead of killing the process, so loops can stop cleanly and the
/// adapter gets closed.
pub fn catch_ctrl_c() {
    INTERRUPTED.store(false, Ordering::SeqCst);
    imp::catch_ctrl_c();
}

pub fn enable_ansi() {
    imp::enable_ansi();
}

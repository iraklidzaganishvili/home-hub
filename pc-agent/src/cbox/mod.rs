//! Claude box: real `claude.exe` sessions in ConPTYs, driven from the phone (K1 pure port + K2 runtime).
pub mod computer;
pub mod deliver;
pub mod discover;
pub mod guide;
pub mod hook;
pub mod inbox;
pub mod live;
pub mod model;
pub mod mux;
pub mod pidfile;
pub mod prompts;
pub mod pty;
pub mod registry;
pub mod routes;
#[cfg(test)]
mod scen_tests;
pub mod sessions;
pub mod slash;
pub mod state;
pub mod tabcolor;
pub mod transcript;
pub mod tmuxpane;
pub mod tree;
pub mod usage;
pub mod viewer;
pub mod wezpane;
pub mod winsize;

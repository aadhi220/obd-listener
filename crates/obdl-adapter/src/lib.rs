//! ELM327 adapters over TCP (Wi-Fi), serial (Bluetooth Classic COM ports) and Bluetooth LE, the ELM327 command
//! layer with strict ISO-TP parsing, the O2 diagnosis, and the `obdlisten` command line.

pub mod ble;
pub mod cli;
mod console;
pub mod diag;
pub mod elm;
mod error;
pub mod ports;
pub mod probe;
pub mod pyfmt;
pub mod stream;
pub mod transport;

pub use ble::{scan_ble, BleTransport};
pub use elm::{Elm327, Logger, Response, PROTOCOLS};
pub use error::AdapterError;
pub use indexmap::IndexMap;
pub use ports::list_ports;
pub use transport::{open, SerialTransport, TcpTransport, Transport};

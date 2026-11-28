use std::fmt;

/// Anything that went wrong talking to the adapter: opening it, a dropped link, an unusable target.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AdapterError {
    pub message: String,
}

impl AdapterError {
    pub fn new(message: impl Into<String>) -> Self {
        AdapterError { message: message.into() }
    }
}

impl fmt::Display for AdapterError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for AdapterError {}

impl From<std::io::Error> for AdapterError {
    fn from(e: std::io::Error) -> Self {
        AdapterError::new(format!("{:?}: {}", e.kind(), e))
    }
}

impl From<serialport::Error> for AdapterError {
    fn from(e: serialport::Error) -> Self {
        AdapterError::new(format!("SerialException: {}", e))
    }
}

impl From<btleplug::Error> for AdapterError {
    fn from(e: btleplug::Error) -> Self {
        AdapterError::new(format!("BLE error: {}", e))
    }
}

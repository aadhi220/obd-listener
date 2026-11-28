//! OBD-II decoding, the dashboard's channel registry and derived channels, recording formats and drive analysis.
//!
//! No network or OS access lives here, so everything is unit-tested in isolation.

pub mod analysis;
pub mod channels;
pub mod decoders;
pub mod py;
pub mod recording;
pub mod value;
pub mod vehicle;

pub use value::Value;

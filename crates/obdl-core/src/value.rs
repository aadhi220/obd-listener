//! A channel value: the dashboard mixes numbers, text (status PIDs, marks) and flags.
//!
//! Integers and floats stay apart on purpose. Live-decoded PIDs give integers for some channels (speed, coolant)
//! while recordings read back as floats, and the drive analysis only applies its plausibility filter to floats.

use std::cmp::Ordering;
use std::fmt;

use serde::ser::{Serialize, Serializer};

use crate::py;

#[derive(Clone, Debug, PartialEq)]
pub enum Value {
    Int(i64),
    Float(f64),
    Text(String),
    Bool(bool),
}

impl Value {
    pub fn text(s: impl Into<String>) -> Value {
        Value::Text(s.into())
    }

    /// The number, for ints, floats and flags (a flag counts as 0/1, as in Python).
    pub fn num(&self) -> Option<f64> {
        match self {
            Value::Int(i) => Some(*i as f64),
            Value::Float(f) => Some(*f),
            Value::Bool(b) => Some(if *b { 1.0 } else { 0.0 }),
            Value::Text(_) => None,
        }
    }

    pub fn is_float(&self) -> bool {
        matches!(self, Value::Float(_))
    }

    /// `isinstance(v, (int, float))` (bool is an int in Python).
    pub fn is_number(&self) -> bool {
        !matches!(self, Value::Text(_))
    }

    pub fn as_text(&self) -> Option<&str> {
        match self {
            Value::Text(s) => Some(s),
            _ => None,
        }
    }

    /// Python truthiness.
    pub fn truthy(&self) -> bool {
        match self {
            Value::Int(i) => *i != 0,
            Value::Float(f) => *f != 0.0,
            Value::Bool(b) => *b,
            Value::Text(s) => !s.is_empty(),
        }
    }

    /// Python `str(v)`: what the recorder writes into a CSV.
    pub fn py_str(&self) -> String {
        match self {
            Value::Int(i) => i.to_string(),
            Value::Float(f) => py::repr(*f),
            Value::Bool(b) => (if *b { "True" } else { "False" }).to_string(),
            Value::Text(s) => s.clone(),
        }
    }

    /// Python `round(v, n)`: ints stay ints.
    pub fn round(&self, n: i32) -> Value {
        match self {
            Value::Float(f) => Value::Float(py::round(*f, n)),
            other => other.clone(),
        }
    }

    /// Python `round(v)`: an int.
    pub fn round0(&self) -> Value {
        match self {
            Value::Float(f) => Value::Int(py::round0(*f)),
            Value::Bool(b) => Value::Int(*b as i64),
            other => other.clone(),
        }
    }

    /// Numeric comparison (None when either side is text).
    pub fn cmp_num(&self, other: &Value) -> Option<Ordering> {
        match (self, other) {
            (Value::Int(a), Value::Int(b)) => Some(a.cmp(b)),
            _ => self.num()?.partial_cmp(&other.num()?),
        }
    }

    pub fn to_json(&self) -> serde_json::Value {
        match self {
            Value::Int(i) => serde_json::Value::from(*i),
            Value::Float(f) => serde_json::Number::from_f64(*f).map(serde_json::Value::Number).unwrap_or(serde_json::Value::Null),
            Value::Bool(b) => serde_json::Value::Bool(*b),
            Value::Text(s) => serde_json::Value::String(s.clone()),
        }
    }
}

impl From<f64> for Value {
    fn from(f: f64) -> Value {
        Value::Float(f)
    }
}

impl From<i64> for Value {
    fn from(i: i64) -> Value {
        Value::Int(i)
    }
}

impl From<bool> for Value {
    fn from(b: bool) -> Value {
        Value::Bool(b)
    }
}

impl From<&str> for Value {
    fn from(s: &str) -> Value {
        Value::Text(s.to_string())
    }
}

impl From<String> for Value {
    fn from(s: String) -> Value {
        Value::Text(s)
    }
}

impl fmt::Display for Value {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.py_str())
    }
}

impl Serialize for Value {
    fn serialize<S: Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        match self {
            Value::Int(i) => s.serialize_i64(*i),
            Value::Float(f) if f.is_finite() => s.serialize_f64(*f),
            Value::Float(_) => s.serialize_none(),
            Value::Bool(b) => s.serialize_bool(*b),
            Value::Text(t) => s.serialize_str(t),
        }
    }
}

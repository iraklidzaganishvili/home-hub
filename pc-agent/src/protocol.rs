use axum::http::{HeaderMap, Uri, header};
use serde::Deserialize;
use subtle::ConstantTimeEq;

pub fn authorized(headers: &HeaderMap, uri: &Uri, token: &str) -> bool {
    let matches = |value: &str| bool::from(value.as_bytes().ct_eq(token.as_bytes()));
    if let Some(value) = headers.get(header::AUTHORIZATION) {
        return value
            .to_str()
            .ok()
            .and_then(|value| value.split_once(' '))
            .is_some_and(|(scheme, value)| {
                scheme.eq_ignore_ascii_case("Bearer") && matches(value)
            });
    }
    let websocket = matches!(
        uri.path(),
        "/api/control/stream" | "/api/control/input" | "/api/control/video"
    ) && headers
        .get(header::UPGRADE)
        .is_some_and(|value| value.as_bytes().eq_ignore_ascii_case(b"websocket"));
    if !websocket {
        return false;
    }
    let params = form_urlencoded::parse(uri.query().unwrap_or_default().as_bytes());
    let mut tokens = params.filter(|(key, _)| key == "token");
    tokens.next().is_some_and(|(_, value)| matches(&value)) && tokens.next().is_none()
}

#[derive(Clone, Copy, Debug, Deserialize)]
pub enum Button {
    #[serde(rename = "l")]
    Left,
    #[serde(rename = "r")]
    Right,
    #[serde(rename = "m")]
    Middle,
}

#[derive(Clone, Copy, Debug, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Modifier {
    Ctrl,
    Alt,
    Shift,
    Win,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "t", rename_all = "lowercase")]
pub enum RemoteInput {
    Ping {
        id: u64,
    },
    Abs {
        x: f64,
        y: f64,
    },
    Rel {
        dx: i32,
        dy: i32,
    },
    Down {
        b: Button,
    },
    Up {
        b: Button,
    },
    Click {
        b: Button,
    },
    Dbl {
        b: Button,
    },
    /// `dy`/`dx` are whole wheel notches; optional `wy`/`wx` are fine wheel units (120 = one notch)
    /// for smooth scrolling, and replace the notches when present.
    Scroll {
        dy: i32,
        dx: i32,
        #[serde(default)]
        wy: Option<i32>,
        #[serde(default)]
        wx: Option<i32>,
    },
    Key {
        k: String,
        #[serde(default)]
        mods: Vec<Modifier>,
    },
    Text {
        s: String,
    },
}

#[derive(Debug, Deserialize)]
pub struct StreamParams {
    pub fps: Option<u32>,
    pub q: Option<u8>,
    pub w: Option<u32>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn auth_only_accepts_query_token_on_websocket_upgrade() {
        let mut headers = HeaderMap::new();
        let health: Uri = "/api/health?token=x%2By".parse().unwrap();
        let control: Uri = "/api/control/stream?fps=15&token=x%2By".parse().unwrap();
        assert!(!authorized(&headers, &health, "x+y"));
        assert!(!authorized(&headers, &control, "x+y"));
        headers.insert(header::UPGRADE, "websocket".parse().unwrap());
        assert!(authorized(&headers, &control, "x+y"));
        assert!(!authorized(&headers, &health, "x+y"));
        let duplicate = "/api/control/input?token=x%2By&token=x%2By"
            .parse()
            .unwrap();
        assert!(!authorized(&headers, &duplicate, "x+y"));
        headers.insert(header::AUTHORIZATION, "Bearer wrong".parse().unwrap());
        assert!(!authorized(&headers, &control, "x+y"));
        headers.insert(header::AUTHORIZATION, "Bearer x+y".parse().unwrap());
        assert!(authorized(&headers, &health, "x+y"));
    }

    #[test]
    fn parses_each_input_message() {
        let examples = [
            r#"{"t":"abs","x":0.5,"y":1}"#,
            r#"{"t":"rel","dx":-5,"dy":4}"#,
            r#"{"t":"down","b":"l"}"#,
            r#"{"t":"up","b":"r"}"#,
            r#"{"t":"click","b":"m"}"#,
            r#"{"t":"dbl","b":"l"}"#,
            r#"{"t":"scroll","dy":-1,"dx":1}"#,
            r#"{"t":"key","k":"a","mods":["ctrl","shift","alt","win"]}"#,
            r#"{"t":"text","s":"გამარჯობა 🙂"}"#,
        ];
        for message in examples {
            assert!(
                serde_json::from_str::<RemoteInput>(message).is_ok(),
                "{message}"
            );
        }
        assert!(matches!(
            serde_json::from_str::<RemoteInput>(r#"{"t":"scroll","dy":0,"dx":0,"wy":-37,"wx":5}"#),
            Ok(RemoteInput::Scroll {
                dy: 0,
                dx: 0,
                wy: Some(-37),
                wx: Some(5)
            })
        ));
        assert!(matches!(
            serde_json::from_str::<RemoteInput>(r#"{"t":"scroll","dy":1,"dx":0}"#),
            Ok(RemoteInput::Scroll {
                wy: None,
                wx: None,
                ..
            })
        ));
        assert!(serde_json::from_str::<RemoteInput>(r#"{"t":"down","b":"other"}"#).is_err());
        assert!(serde_json::from_str::<RemoteInput>(r#"{"t":"abs","x":null,"y":0}"#).is_err());
    }
}

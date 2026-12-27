//! Just enough JSON. Numbers keep their text and objects their order, so a settings file comes back as it was.

#[derive(Clone, Debug, PartialEq)]
pub enum Json {
    Null,
    Bool(bool),
    Num(String),
    Str(String),
    List(Vec<Json>),
    Map(Vec<(String, Json)>),
}

use Json::*;

pub fn s(t: impl Into<String>) -> Json {
    Str(t.into())
}

pub fn map<const N: usize>(l: [(&str, Json); N]) -> Json {
    Map(l.into_iter().map(|(k, v)| (k.to_string(), v)).collect())
}

impl Json {
    pub fn parse(t: &str) -> Option<Json> {
        let mut p = Parser { b: t.trim_start_matches('\u{feff}').as_bytes(), i: 0, deep: 0 };
        let v = p.value()?;
        p.space();
        (p.i == p.b.len()).then_some(v)
    }
    pub fn get(&self, k: &str) -> &Json {
        match self {
            Map(m) => m.iter().find(|x| x.0 == k).map(|x| &x.1).unwrap_or(&Null),
            _ => &Null,
        }
    }
    /// The value under a name, made empty when it is not there yet.
    pub fn entry(&mut self, k: &str) -> Option<&mut Json> {
        let Map(m) = self else { return None };
        let i = m.iter().position(|x| x.0 == k).unwrap_or_else(|| {
            m.push((k.into(), Map(vec![])));
            m.len() - 1
        });
        Some(&mut m[i].1)
    }
    pub fn str(&self) -> Option<&str> {
        if let Str(t) = self { Some(t) } else { None }
    }
    pub fn num(&self) -> Option<f64> {
        match self {
            Num(t) => t.parse().ok().filter(|v: &f64| v.is_finite()),
            _ => None,
        }
    }
    pub fn text(&self) -> String {
        let mut o = String::new();
        self.write(&mut o, None);
        o
    }
    pub fn pretty(&self) -> String {
        let mut o = String::new();
        self.write(&mut o, Some(0));
        o + "\n"
    }
    fn write(&self, o: &mut String, level: Option<usize>) {
        let line = |o: &mut String, n: usize| {
            if level.is_some() {
                o.push('\n');
                o.push_str(&"  ".repeat(n));
            }
        };
        let n = level.unwrap_or(0);
        match self {
            Null => o.push_str("null"),
            Bool(b) => o.push_str(if *b { "true" } else { "false" }),
            Num(t) => o.push_str(t),
            Str(t) => quote(t, o),
            List(l) if l.is_empty() => o.push_str("[]"),
            Map(m) if m.is_empty() => o.push_str("{}"),
            List(l) => {
                o.push('[');
                for (i, v) in l.iter().enumerate() {
                    if i > 0 {
                        o.push(',');
                    }
                    line(o, n + 1);
                    v.write(o, level.map(|n| n + 1));
                }
                line(o, n);
                o.push(']');
            }
            Map(m) => {
                o.push('{');
                for (i, (k, v)) in m.iter().enumerate() {
                    if i > 0 {
                        o.push(',');
                    }
                    line(o, n + 1);
                    quote(k, o);
                    o.push_str(if level.is_some() { ": " } else { ":" });
                    v.write(o, level.map(|n| n + 1));
                }
                line(o, n);
                o.push('}');
            }
        }
    }
}

fn quote(t: &str, o: &mut String) {
    o.push('"');
    for c in t.chars() {
        match c {
            '"' => o.push_str("\\\""),
            '\\' => o.push_str("\\\\"),
            '\n' => o.push_str("\\n"),
            c if (c as u32) < 32 => o.push_str(&format!("\\u{:04x}", c as u32)),
            c => o.push(c),
        }
    }
    o.push('"');
}

struct Parser<'a> {
    b: &'a [u8],
    i: usize,
    deep: usize,
}

impl Parser<'_> {
    fn space(&mut self) {
        while self.b.get(self.i).is_some_and(|c| b" \t\r\n".contains(c)) {
            self.i += 1;
        }
    }
    fn eat(&mut self, c: u8) -> Option<()> {
        self.space();
        (self.b.get(self.i) == Some(&c)).then(|| self.i += 1)
    }
    fn word(&mut self, w: &str, v: Json) -> Option<Json> {
        self.b[self.i..].starts_with(w.as_bytes()).then(|| {
            self.i += w.len();
            v
        })
    }
    fn value(&mut self) -> Option<Json> {
        self.space();
        if self.deep > 100 {
            return None;
        }
        match *self.b.get(self.i)? {
            b'n' => self.word("null", Null),
            b't' => self.word("true", Bool(true)),
            b'f' => self.word("false", Bool(false)),
            b'"' => self.string().map(Str),
            b'[' | b'{' => {
                let list = self.b[self.i] == b'[';
                self.i += 1;
                self.deep += 1;
                let (mut l, mut m) = (vec![], vec![]);
                let end = if list { b']' } else { b'}' };
                if self.eat(end).is_none() {
                    loop {
                        if list {
                            l.push(self.value()?);
                        } else {
                            self.space();
                            let k = self.string()?;
                            self.eat(b':')?;
                            m.push((k, self.value()?));
                        }
                        if self.eat(b',').is_none() {
                            self.eat(end)?;
                            break;
                        }
                    }
                }
                self.deep -= 1;
                Some(if list { List(l) } else { Map(m) })
            }
            _ => {
                let from = self.i;
                while self.b.get(self.i).is_some_and(|c| b"+-0123456789.eE".contains(c)) {
                    self.i += 1;
                }
                let t = std::str::from_utf8(&self.b[from..self.i]).ok()?;
                t.parse::<f64>().ok()?;
                Some(Num(t.into()))
            }
        }
    }
    fn hex(&mut self) -> Option<u32> {
        let t = std::str::from_utf8(self.b.get(self.i..self.i + 4)?).ok()?;
        self.i += 4;
        u32::from_str_radix(t, 16).ok()
    }
    fn string(&mut self) -> Option<String> {
        if self.b.get(self.i) != Some(&b'"') {
            return None;
        }
        self.i += 1;
        let mut o = vec![];
        loop {
            let c = *self.b.get(self.i)?;
            self.i += 1;
            match c {
                b'"' => return String::from_utf8(o).ok(),
                b'\\' => {
                    let e = *self.b.get(self.i)?;
                    self.i += 1;
                    let c = match e {
                        b'n' => '\n',
                        b't' => '\t',
                        b'r' => '\r',
                        b'b' => '\u{8}',
                        b'f' => '\u{c}',
                        b'"' | b'\\' | b'/' => e as char,
                        b'u' => {
                            let mut u = self.hex()?;
                            if (0xD800..0xDC00).contains(&u) && self.b[self.i..].starts_with(b"\\u") {
                                self.i += 2;
                                let low = self.hex()?;
                                u = 0x10000 + ((u - 0xD800) << 10) + (low.wrapping_sub(0xDC00) & 0x3FF);
                            }
                            char::from_u32(u).unwrap_or('\u{fffd}')
                        }
                        _ => return None,
                    };
                    o.extend(c.encode_utf8(&mut [0; 4]).as_bytes());
                }
                c => o.push(c),
            }
        }
    }
}

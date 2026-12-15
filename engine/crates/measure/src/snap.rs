//! Bounded path extraction and snapping in PDF user space, including nested Form XObjects.
use crate::{Point, Result, check_points, distance, invalid};
use pdfcraft_content::{Matrix, Op, ops};
use pdfcraft_cos::{Dict, Document, ObjRef, Object};
use serde::Serialize;
use std::collections::HashSet;

const MAX_SEGMENTS: usize = 20_000;
const MAX_PATHS: usize = 10_000;
const MAX_PATH_COMMANDS: usize = 100_000;
/// Endpoints and midpoints together, across the whole page.
const MAX_TARGETS: usize = 2 * MAX_SEGMENTS;
const MAX_BYTES: usize = 16 * 1024 * 1024;
/// One painted vector path, grouped at its painting operator. Curves are flattened to
/// bounded line segments at a 0.2 user-unit tolerance; bounds are over that approximation.
#[derive(Clone, Debug, PartialEq)]
pub struct VectorPath {
    pub segments: Vec<[Point; 2]>,
    pub rect: [f64; 4],
    pub commands: Vec<String>,
    pub paint_operator: String,
    pub fill_rule: Option<String>,
    pub stroke_color: Option<String>,
    pub fill_color: Option<String>,
    pub line_width: Option<f64>,
    pub line_cap: Option<i64>,
    pub line_join: Option<i64>,
    pub dash_pattern: Option<String>,
    /// Number of nested Form XObjects containing this path; page content is depth 0.
    pub form_depth: usize,
    /// Resource-name ancestry from the page into nested Form XObjects.
    pub form_path: Vec<String>,
}

#[derive(Clone, Debug, Default)]
pub struct Geometry {
    pub segments: Vec<[Point; 2]>,
    pub paths: Vec<VectorPath>,
    pub endpoints: Vec<Point>,
    pub midpoints: Vec<Point>,
    /// Path-construction operator names while this value is used as a path accumulator.
    commands: Vec<String>,
    /// A limit stopped extraction early (segments, paths, targets, bytes, streams, nesting).
    pub truncated: bool,
    /// Content streams that couldn't be decoded and were skipped.
    pub unreadable: usize,
}

#[derive(Clone, Debug, Default)]
struct PaintStyle {
    stroke_color: Option<String>,
    fill_color: Option<String>,
    line_width: Option<f64>,
    line_cap: Option<i64>,
    line_join: Option<i64>,
    dash_pattern: Option<String>,
}

fn bounded_preview(mut value: String, limit: usize) -> String {
    if value.len() > limit {
        let mut end = limit;
        while !value.is_char_boundary(end) {
            end -= 1;
        }
        value.truncate(end);
        value.push('…');
    }
    value
}

fn colour_description(op: &Op) -> String {
    let name = String::from_utf8_lossy(&op.op);
    let numbers = match name.as_ref() {
        "RG" | "rg" => op.nums::<3>().map(|v| v.to_vec()),
        "G" | "g" => op.nums::<1>().map(|v| v.to_vec()),
        "K" | "k" => op.nums::<4>().map(|v| v.to_vec()),
        _ => None,
    };
    let value = match numbers {
        Some(values) => format!("{name}({})", values.iter().map(|v| format!("{v:.4}")).collect::<Vec<_>>().join(", ")),
        None => format!("{name}{:?}", op.operands),
    };
    bounded_preview(value, 160)
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum SnapKind {
    Endpoint,
    Midpoint,
    Intersection,
    Path,
}
#[derive(Clone, Copy, Debug, PartialEq, Serialize)]
pub struct Snap {
    pub point: Point,
    pub kind: SnapKind,
    pub distance: f64,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SnapOptions {
    pub endpoints: bool,
    pub midpoints: bool,
    pub intersections: bool,
    pub paths: bool,
}
impl Default for SnapOptions {
    fn default() -> Self {
        Self { endpoints: true, midpoints: true, intersections: true, paths: true }
    }
}
fn dot(a: Point, b: Point) -> f64 {
    a[0] * b[0] + a[1] * b[1]
}
fn sub(a: Point, b: Point) -> Point {
    [a[0] - b[0], a[1] - b[1]]
}
fn cross(a: Point, b: Point) -> f64 {
    a[0] * b[1] - a[1] * b[0]
}
pub fn intersection(a: Point, b: Point, c: Point, d: Point) -> Option<Point> {
    let r = sub(b, a);
    let s = sub(d, c);
    let denominator = cross(r, s);
    if !denominator.is_finite() || denominator.abs() < 1e-12 {
        return None;
    }
    let t = cross(sub(c, a), s) / denominator;
    let u = cross(sub(c, a), r) / denominator;
    if (0.0..=1.0).contains(&t) && (0.0..=1.0).contains(&u) { Some([a[0] + t * r[0], a[1] + t * r[1]]) } else { None }
}
fn nearest(p: Point, a: Point, b: Point) -> Point {
    let v = sub(b, a);
    let length = dot(v, v);
    if length < 1e-18 {
        return a;
    }
    let t = (dot(sub(p, a), v) / length).clamp(0.0, 1.0);
    [a[0] + v[0] * t, a[1] + v[1] * t]
}
/// Save a subpath's implicit closing edge for fill operations. An unpainted or
/// stroke-only open path must not gain that edge.
fn remember_close(closures: &mut Vec<[Point; 2]>, current: Option<Point>, start: Option<Point>) -> bool {
    if let (Some(a), Some(b)) = (current, start)
        && distance(a, b) > 1e-9
    {
        if closures.len() >= MAX_SEGMENTS {
            return false;
        }
        closures.push([a, b]);
    }
    true
}

impl Geometry {
    /// Dense intersection searches are capped independently from path extraction.
    pub fn intersection_limited(&self, at: Point, tolerance: f64) -> bool {
        self.segments.iter().filter(|[a, b]| distance(at, nearest(at, *a, *b)) <= tolerance).take(257).count() > 256
    }
    pub fn snap(&self, at: Point, tolerance: f64, options: SnapOptions) -> Result<Option<Snap>> {
        check_points(&[at])?;
        if !tolerance.is_finite() || !(0.0..=10_000.0).contains(&tolerance) {
            return Err(invalid("snap tolerance must be between 0 and 10000 user units"));
        }
        let mut best: Option<Snap> = None;
        let consider = |best: &mut Option<Snap>, p: Point, kind: SnapKind| {
            let distance = distance(at, p);
            // Discrete targets take precedence over projections at the same distance.
            if distance <= tolerance && best.is_none_or(|b| distance < b.distance - 1e-9) {
                *best = Some(Snap { point: p, kind, distance });
            }
        };
        if options.endpoints {
            for &p in &self.endpoints {
                consider(&mut best, p, SnapKind::Endpoint);
            }
        }
        if options.midpoints {
            for &p in &self.midpoints {
                consider(&mut best, p, SnapKind::Midpoint);
            }
        }
        // Only segments in the pointer's neighbourhood participate in intersection tests.
        // Cap the local quadratic work even on a malicious densely overlapping drawing.
        let local: Vec<_> = self.segments.iter().filter(|[a, b]| distance(at, nearest(at, *a, *b)) <= tolerance).take(256).collect();
        if options.intersections {
            for (i, s) in local.iter().enumerate() {
                for t in local.iter().skip(i + 1) {
                    if let Some(p) = intersection(s[0], s[1], t[0], t[1]) {
                        consider(&mut best, p, SnapKind::Intersection);
                    }
                }
            }
        }
        if options.paths && best.is_none() {
            for [a, b] in &self.segments {
                consider(&mut best, nearest(at, *a, *b), SnapKind::Path);
            }
        }
        Ok(best)
    }
    fn targets(&self) -> usize {
        self.endpoints.len().saturating_add(self.midpoints.len())
    }
    /// Whether the segment was accepted (finite, non-degenerate and within the cap).
    fn segment(&mut self, a: Point, b: Point) -> bool {
        if self.segments.len() >= MAX_SEGMENTS {
            self.truncated = true;
            return false;
        }
        if check_points(&[a, b]).is_ok() && distance(a, b) > 1e-9 {
            self.segments.push([a, b]);
            return true;
        }
        false
    }
    /// Snap targets are recorded only for accepted geometry, and are capped.
    fn target(&mut self, ends: [Point; 2], mid: Point) {
        if self.targets() >= MAX_TARGETS {
            self.truncated = true;
            return;
        }
        self.endpoints.extend(ends);
        self.midpoints.push(mid);
    }
    fn edge(&mut self, a: Point, b: Point) {
        if self.segment(a, b) {
            self.target([a, b], [(a[0] + b[0]) / 2.0, (a[1] + b[1]) / 2.0]);
        }
    }
    fn curve(&mut self, points: [Point; 4], depth: usize) {
        let [a, b, c, d] = points;
        if self.segments.len() >= MAX_SEGMENTS {
            self.truncated = true;
            return;
        }
        if depth >= 12 || distance(b, nearest(b, a, d)).max(distance(c, nearest(c, a, d))) <= 0.2 {
            self.segment(a, d);
            return;
        }
        let avg = |a: Point, b: Point| [(a[0] + b[0]) / 2.0, (a[1] + b[1]) / 2.0];
        let (ab, bc, cd) = (avg(a, b), avg(b, c), avg(c, d));
        let (abc, bcd) = (avg(ab, bc), avg(bc, cd));
        let mid = avg(abc, bcd);
        self.curve([a, ab, abc, mid], depth + 1);
        self.curve([mid, bcd, cd, d], depth + 1);
    }
}
/// Rotate a proposed vertex onto the nearest 45-degree ray from the last vertex.
pub fn constrain(last: Point, point: Point) -> Point {
    let v = sub(point, last);
    let length = v[0].hypot(v[1]);
    let angle = (v[1].atan2(v[0]) / std::f64::consts::FRAC_PI_4).round() * std::f64::consts::FRAC_PI_4;
    [last[0] + length * angle.cos(), last[1] + length * angle.sin()]
}
struct Walker<'a> {
    doc: &'a Document,
    geometry: Geometry,
    seen: HashSet<ObjRef>,
    bytes: usize,
    streams: usize,
    path_commands: usize,
    form_path: Vec<String>,
}
impl Walker<'_> {
    fn command(&mut self, path: &mut Geometry, name: impl Into<String>) -> bool {
        if self.path_commands >= MAX_PATH_COMMANDS {
            self.geometry.truncated = true;
            return false;
        }
        self.path_commands += 1;
        path.commands.push(name.into());
        true
    }

    fn walk(&mut self, object: &Object, resources: &Dict, initial: Matrix, style: PaintStyle, depth: usize) -> Result<()> {
        if depth >= 32 || self.streams >= 4096 || self.geometry.truncated {
            self.geometry.truncated = true;
            return Ok(());
        }
        let o = self.doc.resolve(object);
        if let Some(arr) = o.as_array() {
            // Contents arrays form one stream; q/Q and paths may span stream boundaries.
            let mut joined = Vec::new();
            for part in arr {
                let s = self.doc.resolve(part);
                if let Object::Stream(s) = s.as_ref() {
                    let remaining = MAX_BYTES.saturating_sub(self.bytes).saturating_sub(joined.len());
                    if remaining == 0 {
                        self.geometry.truncated = true;
                        break;
                    }
                    // An undecodable part is skipped; the parts before it still snap.
                    match s.decoded_within(remaining) {
                        Ok(data) => {
                            joined.extend(data);
                            // A space, as the renderer joins pieces: a trailing comment runs on.
                            joined.push(b' ');
                        }
                        Err(_) => self.decode_failed(remaining),
                    }
                }
            }
            return self.ops(&joined, resources, initial, style, depth);
        }
        let Object::Stream(stream) = o.as_ref() else { return Ok(()) };
        let remaining = MAX_BYTES.saturating_sub(self.bytes);
        if remaining == 0 {
            self.geometry.truncated = true;
            return Ok(());
        }
        match stream.decoded_within(remaining) {
            Ok(data) => self.ops(&data, resources, initial, style, depth),
            Err(_) => {
                self.decode_failed(remaining);
                Ok(())
            }
        }
    }
    /// A tolerant decode fails on an unsupported filter or once it has produced `remaining` bytes,
    /// so a failure uses up the byte budget: repeating a failing stream cannot repeat that work.
    fn decode_failed(&mut self, remaining: usize) {
        self.geometry.unreadable = self.geometry.unreadable.saturating_add(1);
        self.bytes = self.bytes.saturating_add(remaining);
    }
    fn ops(&mut self, data: &[u8], resources: &Dict, initial: Matrix, mut style: PaintStyle, depth: usize) -> Result<()> {
        self.bytes = self.bytes.saturating_add(data.len());
        self.streams = self.streams.saturating_add(1);
        let mut matrix = initial;
        let mut stack: Vec<(Matrix, PaintStyle)> = Vec::new();
        let mut start = None;
        let mut current = None;
        let mut closures = Vec::new();
        let mut path = Geometry::default();
        // Read on the first `Do` and kept: resolving a direct dictionary copies it.
        let mut xobjects = None;
        let point = |m: Matrix, x: f64, y: f64| {
            let (x, y) = m.apply(x, y);
            [x, y]
        };
        for op in ops(data) {
            if self.geometry.segments.len().saturating_add(path.segments.len()) >= MAX_SEGMENTS
                || self.geometry.targets().saturating_add(path.targets()) >= MAX_TARGETS
            {
                self.geometry.truncated = true;
                break;
            }
            match String::from_utf8_lossy(&op.op).as_ref() {
                "q" => {
                    if stack.len() < 256 {
                        stack.push((matrix, style.clone()));
                    } else {
                        // Later transforms can't be tracked reliably; keep what was found.
                        self.geometry.truncated = true;
                        break;
                    }
                }
                "Q" => {
                    if let Some((saved_matrix, saved_style)) = stack.pop() {
                        matrix = saved_matrix;
                        style = saved_style;
                    } else {
                        matrix = initial;
                    }
                }
                "cm" => {
                    if let Some(m) = Matrix::from_operands(&op.operands) {
                        matrix = m.then(&matrix);
                    }
                }
                "RG" | "G" | "K" | "SC" | "SCN" => style.stroke_color = Some(colour_description(&op)),
                "rg" | "g" | "k" | "sc" | "scn" => style.fill_color = Some(colour_description(&op)),
                "w" => style.line_width = op.operands.last().and_then(Object::as_f64),
                "J" => style.line_cap = op.operands.last().and_then(Object::as_int),
                "j" => style.line_join = op.operands.last().and_then(Object::as_int),
                "d" => style.dash_pattern = Some(bounded_preview(format!("{:?}", op.operands), 160)),
                "m" => {
                    if let Some([x, y]) = op.nums::<2>() {
                        if !self.command(&mut path, "m") { break; }
                        if !remember_close(&mut closures, current, start) {
                            self.geometry.truncated = true;
                            break;
                        }
                        let p = point(matrix, x, y);
                        current = Some(p);
                        start = Some(p);
                    }
                }
                "l" => {
                    if let (Some(a), Some([x, y])) = (current, op.nums::<2>()) {
                        if !self.command(&mut path, "l") { break; }
                        let b = point(matrix, x, y);
                        path.edge(a, b);
                        current = Some(b);
                    }
                }
                "c" | "v" | "y" => {
                    if let Some(a) = current {
                        if !self.command(&mut path, String::from_utf8_lossy(&op.op).into_owned()) { break; }
                        let curve = match String::from_utf8_lossy(&op.op).as_ref() {
                            "c" => op
                                .nums::<6>()
                                .map(|[x1, y1, x2, y2, x3, y3]| [a, point(matrix, x1, y1), point(matrix, x2, y2), point(matrix, x3, y3)]),
                            "v" => op.nums::<4>().map(|[x2, y2, x3, y3]| [a, a, point(matrix, x2, y2), point(matrix, x3, y3)]),
                            _ => op.nums::<4>().map(|[x1, y1, x3, y3]| {
                                let d = point(matrix, x3, y3);
                                [a, point(matrix, x1, y1), d, d]
                            }),
                        };
                        if let Some([a, b, c, d]) = curve
                            && check_points(&[a, b, c, d]).is_ok()
                        {
                            let before = path.segments.len();
                            path.curve([a, b, c, d], 0);
                            if path.segments.len() > before {
                                path.target([a, d], [(a[0] + 3.0 * b[0] + 3.0 * c[0] + d[0]) / 8.0, (a[1] + 3.0 * b[1] + 3.0 * c[1] + d[1]) / 8.0]);
                            }
                            current = Some(d);
                        }
                    }
                }
                "h" => {
                    if let (Some(a), Some(b)) = (current, start) {
                        if !self.command(&mut path, "h") { break; }
                        path.edge(a, b);
                        current = Some(b);
                    }
                }
                "re" => {
                    if let Some([x, y, w, h]) = op.nums::<4>() {
                        if !self.command(&mut path, "re") { break; }
                        if !remember_close(&mut closures, current, start) {
                            self.geometry.truncated = true;
                            break;
                        }
                        let a = point(matrix, x, y);
                        let b = point(matrix, x + w, y);
                        let c = point(matrix, x + w, y + h);
                        let d = point(matrix, x, y + h);
                        for (f, t) in [(a, b), (b, c), (c, d), (d, a)] {
                            path.edge(f, t);
                        }
                        current = Some(a);
                        start = Some(a);
                    }
                }
                "S" | "s" | "f" | "F" | "f*" | "B" | "B*" | "b" | "b*" => {
                    let paint = String::from_utf8_lossy(&op.op);
                    if matches!(paint.as_ref(), "f" | "F" | "f*" | "B" | "B*" | "b" | "b*") {
                        if !remember_close(&mut closures, current, start) {
                            self.geometry.truncated = true;
                            break;
                        }
                        // Filling implicitly closes every open subpath, not just the last one.
                        // Stroke-only S leaves its open subpaths unchanged.
                        for [a, b] in closures.drain(..) {
                            if self.geometry.segments.len().saturating_add(path.segments.len()) >= MAX_SEGMENTS
                                || self.geometry.targets().saturating_add(path.targets()) >= MAX_TARGETS
                            {
                                path.truncated = true;
                                break;
                            }
                            path.edge(a, b);
                        }
                    } else if paint == "s"
                        && let (Some(a), Some(b)) = (current, start)
                    {
                        path.edge(a, b);
                    }
                    let path_segments = std::mem::take(&mut path.segments);
                    let path_commands = std::mem::take(&mut path.commands);
                    if !path_segments.is_empty() {
                        let mut rect = [f64::INFINITY, f64::INFINITY, f64::NEG_INFINITY, f64::NEG_INFINITY];
                        for [a, b] in &path_segments {
                            for p in [a, b] {
                                rect[0] = rect[0].min(p[0]);
                                rect[1] = rect[1].min(p[1]);
                                rect[2] = rect[2].max(p[0]);
                                rect[3] = rect[3].max(p[1]);
                            }
                        }
                        let fill = matches!(paint.as_ref(), "f" | "F" | "f*" | "B" | "B*" | "b" | "b*");
                        let stroke = matches!(paint.as_ref(), "S" | "s" | "B" | "B*" | "b" | "b*");
                        let paint_operator = paint.into_owned();
                        let fill_rule = fill.then(|| if paint_operator.ends_with('*') { "even-odd".into() } else { "nonzero".into() });
                        if self.geometry.paths.len() < MAX_PATHS {
                            self.geometry.paths.push(VectorPath {
                                segments: path_segments.clone(),
                                rect,
                                commands: path_commands,
                                paint_operator,
                                fill_rule,
                                stroke_color: stroke.then(|| style.stroke_color.clone()).flatten(),
                                fill_color: fill.then(|| style.fill_color.clone()).flatten(),
                                line_width: stroke.then_some(style.line_width).flatten(),
                                line_cap: stroke.then_some(style.line_cap).flatten(),
                                line_join: stroke.then_some(style.line_join).flatten(),
                                dash_pattern: stroke.then(|| style.dash_pattern.clone()).flatten(),
                                form_depth: depth,
                                form_path: self.form_path.clone(),
                            });
                        } else {
                            self.geometry.truncated = true;
                        }
                        self.geometry.segments.extend(path_segments);
                    }
                    self.geometry.endpoints.append(&mut path.endpoints);
                    self.geometry.midpoints.append(&mut path.midpoints);
                    self.geometry.truncated |= path.truncated;
                    closures.clear();
                    current = None;
                    start = None;
                }
                "n" => {
                    self.geometry.truncated |= path.truncated;
                    path = Geometry::default();
                    closures.clear();
                    current = None;
                    start = None;
                }
                "Do" => {
                    if let Some(name) = op.name(0) {
                        let xobjects = xobjects.get_or_insert_with(|| {
                            #[cfg(test)]
                            XOBJECT_DICT_READS.with(|n| n.set(n.get() + 1));
                            resources.get(b"XObject").map(|o| self.doc.resolve(o))
                        });
                        if let Some(o) = xobjects.as_ref().and_then(|o| o.as_dict()).and_then(|d| d.get(name)) {
                            let r = o.as_ref();
                            if r.is_some_and(|r| self.seen.contains(&r)) {
                                continue;
                            }
                            let form = self.doc.resolve(o);
                            if let Object::Stream(s) = form.as_ref()
                                && s.dict.name(b"Subtype") == Some(b"Form")
                            {
                                let m = s
                                    .dict
                                    .get(b"Matrix")
                                    .map(|m| self.doc.resolve(m))
                                    .and_then(|o| o.as_array().and_then(|a| Matrix::from_operands(a)))
                                    .unwrap_or_default()
                                    .then(&matrix);
                                let own = s.dict.get(b"Resources").map(|o| self.doc.resolve(o));
                                let res = own.as_ref().and_then(|o| o.as_dict()).unwrap_or(resources);
                                if let Some(r) = r {
                                    self.seen.insert(r);
                                }
                                let resource_name = bounded_preview(String::from_utf8_lossy(name).into_owned(), 128);
                                self.form_path.push(resource_name);
                                let nested = self.walk(o, res, m, style.clone(), depth + 1);
                                self.form_path.pop();
                                if let Some(r) = r {
                                    self.seen.remove(&r);
                                }
                                nested?;
                            }
                        }
                    }
                }
                _ => {}
            }
        }
        Ok(())
    }
}
#[cfg(test)]
thread_local! {
    /// Times a content stream's `/XObject` resources were read.
    pub(crate) static XOBJECT_DICT_READS: std::cell::Cell<usize> = const { std::cell::Cell::new(0) };
}

pub fn geometry(doc: &Document, page_index: usize) -> Result<Geometry> {
    let p = crate::page(doc, page_index)?;
    let resources = p.dict.get(b"Resources").map(|o| doc.resolve(o));
    let empty = Dict::new();
    let resources = resources.as_ref().and_then(|o| o.as_dict()).unwrap_or(&empty);
    let mut walker = Walker { doc, geometry: Geometry::default(), seen: HashSet::new(), bytes: 0, streams: 0, path_commands: 0, form_path: Vec::new() };
    // Extraction is lenient: limits and unreadable streams are reported in the geometry.
    if let Some(contents) = p.dict.get(b"Contents") {
        walker.walk(contents, resources, Matrix::IDENTITY, PaintStyle::default(), 0)?;
    }
    Ok(walker.geometry)
}

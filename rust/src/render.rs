//! Display list: the only thing the Android view needs to draw a frame.
//!
//! The list is a flat `f32` buffer (no per-frame allocation on the JVM side)
//! with every coordinate already in screen dp. Cards outside the screen are
//! culled here so a large canvas costs nothing to draw.
//!
//! Layout (see `HEADER` for the leading fields):
//!   header (fields 17..21 are the canvas origin on screen, each coordinate split into
//!   an f32 high part and an f32 remainder so a background tiled on the canvas stays
//!   exact far from the origin), then `n_cards * CARD_STRIDE`, `n_links * LINK_STRIDE`, `n_ui * UI_STRIDE`.

use crate::dock::DockItem;
use crate::launcher::Launcher;
use crate::ui::UiId;
use crate::workspace::{Rect, Vec2};

pub const HEADER: usize = 21;
pub const CARD_STRIDE: usize = 7;
pub const LINK_STRIDE: usize = 4;
pub const UI_STRIDE: usize = 7;

pub const CARD_SELECTED: u32 = 1;
pub const CARD_DRAGGING: u32 = 2;
pub const CARD_UNAVAILABLE: u32 = 4;
pub const CARD_SNAP_X: u32 = 8;
pub const CARD_SNAP_Y: u32 = 16;
pub const CARD_NO_PREVIEW: u32 = 32;

pub const UI_PRESSED: u32 = 1;
pub const UI_FILLED: u32 = 2;
pub const UI_DRAG_OVER: u32 = 4;
pub const UI_DRAG_SOURCE: u32 = 8;

/// Reusable per-frame buffers. Allocating these inside `render` once per vsync
/// creates steady GC/allocator pressure on 90/120 Hz displays; the process owns
/// one instance and only clears it between frames.
#[derive(Default)]
pub struct RenderScratch {
    pub sizes: Vec<u32>,
    pub visible: Vec<bool>,
    pub card_data: Vec<f32>,
    pub link_data: Vec<f32>,
    pub ui_data: Vec<f32>,
    pub groups: Vec<usize>,
    pub pairs: Vec<(usize, usize)>,
}

/// Dots closer than this (dp) are skipped by doubling the spacing, so the grid
/// stays readable and cheap at every zoom level.
const MIN_DOT_PITCH: f64 = 14.0;
/// Cards this far (dp) beyond the screen edge are still drawn so shadows and
/// group links don't pop in.
const CULL_MARGIN: f64 = 24.0;

fn ui_code(id: UiId) -> (f32, f32) {
    match id {
        UiId::DockSlot(i) => (0.0, f32::from(i)),
        UiId::Drawer => (1.0, 0.0),
        UiId::Overview => (2.0, 0.0),
        UiId::Recent => (3.0, 0.0),
        UiId::ToolCenter => (4.0, 0.0),
        UiId::ToolGroup => (5.0, 0.0),
        UiId::ToolPin => (6.0, 0.0),
        UiId::ToolRemove => (7.0, 0.0),
        UiId::ToolPreview => (8.0, 0.0),
        UiId::CardPreview => (9.0, 0.0),
    }
}

impl Launcher {
    /// Version of the card/dock string tables; changes whenever order, labels
    /// or dock contents change (not on plain movement).
    pub fn layout_version(&self) -> u32 {
        self.layout_version
    }

    /// Strings the view needs next to the numeric display list, one record per
    /// line: `c\tkey\tlabel\tavail` for each card in z-order, `d\tslot\tkey` for
    /// a dock app slot, `f\tslot\tname\tkey...` for a dock folder. Cards appear
    /// in the same order as the list.
    pub fn string_table(&self) -> String {
        let mut s = String::new();
        for c in &self.cards {
            s.push_str(&format!("c\t{}\t{}\t{}\n", c.key, c.label.replace(['\t', '\n'], " "), u8::from(c.available)));
        }
        for (i, slot) in self.dock.slots().iter().enumerate() {
            match slot {
                Some(DockItem::App(k)) => s.push_str(&format!("d\t{i}\t{k}\n")),
                Some(DockItem::Folder(f)) => {
                    s.push_str(&format!("f\t{i}\t{}", f.name.replace(['\t', '\n'], " ")));
                    for a in &f.apps {
                        s.push('\t');
                        s.push_str(a);
                    }
                    s.push('\n');
                }
                None => {}
            }
        }
        s
    }

    /// Fill `out` with the display list for the current camera. `out` is cleared
    /// first; its capacity is reused across frames. Convenience wrapper for tests;
    /// the frame loop uses `render_with` with a process-wide scratch buffer.
    pub fn render(&mut self, out: &mut Vec<f32>) {
        let mut scratch = RenderScratch::default();
        self.render_with(out, &mut scratch);
    }

    /// Same as `render`, but reuses every temporary buffer. No heap allocation is
    /// needed after the first few frames.
    pub fn render_with(&mut self, out: &mut Vec<f32>, s: &mut RenderScratch) {
        out.clear();
        let cam = self.camera;
        let vp = self.viewport;
        let zoom = cam.zoom;

        // Background: dots at a spacing that doubles until readable.
        let mut spacing = self.cfg.dot_spacing * zoom;
        while spacing < MIN_DOT_PITCH && spacing > 0.0 {
            spacing *= 2.0;
        }
        let origin = cam.canvas_to_screen(Vec2::ZERO);
        let ox = origin.x.rem_euclid(spacing);
        let oy = origin.y.rem_euclid(spacing);
        let split = |v: f64| {
            let hi = v as f32;
            (hi, (v - f64::from(hi)) as f32)
        };
        let (origin_x_hi, origin_x_lo) = split(origin.x);
        let (origin_y_hi, origin_y_lo) = split(origin.y);
        let dot_r = (1.1 + 0.9 * zoom.clamp(0.0, 1.5)).min(2.4);

        let layout = self.ui_layout();
        let pressed = self.pressed_ui();
        let dragging = self.dragging_card();
        let snap_flags = self.drag_snap_flags();
        let dock_drag = self.dock_drag();

        // Copy the cached adjacency out in one go: `geometry()` needs `&mut self`,
        // so it cannot be borrowed while the scratch fields are being filled.
        s.groups.clear();
        s.pairs.clear();
        {
            let g = self.geometry();
            s.groups.extend_from_slice(&g.groups);
            s.pairs.extend(g.pairs.iter().map(|&(a, b, _)| (a, b)));
        }
        s.sizes.clear();
        s.sizes.resize(self.cards.len(), 0);
        for &g in &s.groups {
            s.sizes[g] += 1;
        }

        let screen = Rect::new(-CULL_MARGIN, -CULL_MARGIN, vp.x + 2.0 * CULL_MARGIN, vp.y + 2.0 * CULL_MARGIN);
        let sr = |r: &Rect| {
            let p = cam.canvas_to_screen(Vec2::new(r.x, r.y));
            Rect::new(p.x, p.y, r.w * zoom, r.h * zoom)
        };

        s.visible.clear();
        s.visible.resize(self.cards.len(), false);
        s.card_data.clear();
        let mut n_cards = 0usize;
        for (i, c) in self.cards.iter().enumerate() {
            let r = sr(&c.rect);
            if !r.intersects(&screen) {
                continue;
            }
            s.visible[i] = true;
            let mut flags = 0u32;
            if self.selected == Some(c.id) {
                flags |= CARD_SELECTED;
            }
            if dragging == Some(c.id) {
                flags |= CARD_DRAGGING;
                if snap_flags & 1 != 0 {
                    flags |= CARD_SNAP_X;
                }
                if snap_flags & 2 != 0 {
                    flags |= CARD_SNAP_Y;
                }
            }
            if !c.available {
                flags |= CARD_UNAVAILABLE;
            }
            if !c.preview {
                flags |= CARD_NO_PREVIEW;
            }
            let grouped = s.sizes[s.groups[i]] > 1;
            s.card_data.extend_from_slice(&[
                i as f32,
                r.x as f32,
                r.y as f32,
                r.w as f32,
                r.h as f32,
                flags as f32,
                if grouped { (s.groups[i] % 6) as f32 } else { -1.0 },
            ]);
            n_cards += 1;
        }

        s.link_data.clear();
        let mut n_links = 0usize;
        for &(a, b) in &s.pairs {
            if !(s.visible[a] || s.visible[b]) {
                continue;
            }
            let pa = cam.canvas_to_screen(self.cards[a].rect.center());
            let pb = cam.canvas_to_screen(self.cards[b].rect.center());
            s.link_data.extend_from_slice(&[pa.x as f32, pa.y as f32, pb.x as f32, pb.y as f32]);
            n_links += 1;
        }

        s.ui_data.clear();
        for item in &layout.items {
            let (kind, slot) = ui_code(item.id);
            let mut flags = 0u32;
            if pressed == Some(item.id) {
                flags |= UI_PRESSED;
            }
            if item.id == UiId::ToolPreview
                && self.selected.and_then(|id| self.card(id)).is_some_and(|c| c.preview)
            {
                flags |= UI_FILLED; // preview currently shown
            }
            if let UiId::DockSlot(i) = item.id {
                if self.dock.item(i as usize).is_some() {
                    flags |= UI_FILLED;
                }
                if let Some((from, over, _)) = dock_drag {
                    if from == i as usize {
                        flags |= UI_DRAG_SOURCE;
                    }
                    if over == i as usize && over != from {
                        flags |= UI_DRAG_OVER;
                    }
                }
            }
            let r = item.rect;
            s.ui_data.extend_from_slice(&[kind, slot, r.x as f32, r.y as f32, r.w as f32, r.h as f32, flags as f32]);
        }
        if let Some((id, r)) = self.card_button() {
            let (kind, slot) = ui_code(UiId::CardPreview);
            let on = self.card(id).is_some_and(|c| c.preview);
            let flags = if on { UI_FILLED } else { 0 };
            s.ui_data.extend_from_slice(&[kind, slot, r.x as f32, r.y as f32, r.w as f32, r.h as f32, flags as f32]);
        }
        let n_ui = s.ui_data.len() / UI_STRIDE;

        let pill = layout.dock_pill;
        let (dd_from, dd_over, dd_x) = dock_drag.map_or((-1.0, -1.0, 0.0), |(f, o, x)| (f as f32, o as f32, x as f32));
        out.extend_from_slice(&[
            self.layout_version as f32,
            zoom as f32,
            spacing as f32,
            ox as f32,
            oy as f32,
            dot_r as f32,
            n_cards as f32,
            n_links as f32,
            n_ui as f32,
            pill.x as f32,
            pill.y as f32,
            pill.w as f32,
            pill.h as f32,
            dd_from,
            dd_over,
            dd_x,
            self.selected.is_some() as u8 as f32,
            origin_x_hi,
            origin_x_lo,
            origin_y_hi,
            origin_y_lo,
        ]);
        debug_assert_eq!(out.len(), HEADER);
        out.extend_from_slice(&s.card_data);
        out.extend_from_slice(&s.link_data);
        out.extend_from_slice(&s.ui_data);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::drawer::AppEntry;
    use crate::launcher::LaunchSource;

    fn launcher() -> Launcher {
        let mut l = Launcher::new();
        l.set_viewport(1080.0, 2400.0, 3.0, [0.0, 72.0, 0.0, 72.0]);
        l.set_apps((0..30).map(|i| AppEntry::new(format!("p{i}"), format!("App {i}"))).collect());
        l
    }

    fn count(buf: &[f32]) -> (usize, usize, usize) {
        (buf[6] as usize, buf[7] as usize, buf[8] as usize)
    }

    #[test]
    fn buffer_length_matches_header_counts() {
        let mut l = launcher();
        for i in 0..5 {
            l.launch_app(&format!("p{i}"), LaunchSource::Drawer);
        }
        let mut b = Vec::new();
        l.render(&mut b);
        let (c, k, u) = count(&b);
        assert_eq!(b.len(), HEADER + c * CARD_STRIDE + k * LINK_STRIDE + u * UI_STRIDE);
        assert_eq!(u, 5 + 3 + 5 + 1, "five slots, drawer, overview, recent + 5 toolbar buttons + the card's round button");
        l.select(None);
        l.render(&mut b);
        let (c, k, u) = count(&b);
        assert_eq!(u, 5 + 3, "no toolbar without a selection");
        assert_eq!(b.len(), HEADER + c * CARD_STRIDE + k * LINK_STRIDE + u * UI_STRIDE);
    }

    #[test]
    fn scratch_reuse_does_not_leak_between_frames() {
        let mut l = launcher();
        l.launch_app("p0", LaunchSource::Drawer);
        let mut scratch = RenderScratch::default();
        let mut first = Vec::new();
        l.render_with(&mut first, &mut scratch);
        let mut second = Vec::new();
        l.render_with(&mut second, &mut scratch);
        assert_eq!(first, second, "two identical frames must match");
        // Moving away must not leave the previous frame's card data behind.
        l.camera.pos = Vec2::new(1.0e6, 0.0);
        let mut third = Vec::new();
        l.render_with(&mut third, &mut scratch);
        assert_eq!(third[6], 0.0, "culled cards must not survive in reused buffers");
    }

    #[test]
    fn origin_is_exact_even_far_from_the_canvas_origin() {
        let mut l = launcher();
        l.camera.zoom = 0.75;
        l.camera.pos = Vec2::new(-1_234_567.891_234_5, 7_654_321.123_456_7);
        let want = l.camera.canvas_to_screen(Vec2::ZERO);
        let mut b = Vec::new();
        l.render(&mut b);
        let x = f64::from(b[17]) + f64::from(b[18]);
        let y = f64::from(b[19]) + f64::from(b[20]);
        assert!((x - want.x).abs() < 1e-4 && (y - want.y).abs() < 1e-4, "{x} {y} vs {want:?}");
        // a plain f32 would be off by far more than that at this distance
        assert!((f64::from(b[17]) - want.x).abs() > 1e-4);
    }

    #[test]
    fn far_cards_are_culled() {
        let mut l = launcher();
        l.launch_app("p0", LaunchSource::Drawer);
        l.camera.pos = Vec2::new(1.0e7, -3.0e6);
        let mut b = Vec::new();
        l.render(&mut b);
        assert_eq!(count(&b).0, 0);
    }

    #[test]
    fn dots_stay_readable_when_zoomed_far_out() {
        let mut l = launcher();
        l.camera.zoom = 0.03;
        let mut b = Vec::new();
        l.render(&mut b);
        assert!(f64::from(b[2]) >= MIN_DOT_PITCH);
        assert!(b[3] >= 0.0 && b[3] < b[2] && b[4] >= 0.0 && b[4] < b[2]);
    }

    #[test]
    fn string_table_matches_card_order() {
        let mut l = launcher();
        l.launch_app("p3", LaunchSource::Drawer);
        l.launch_app("p1", LaunchSource::Drawer);
        let t = l.string_table();
        let cards: Vec<&str> = t.lines().filter(|x| x.starts_with("c\t")).collect();
        assert_eq!(cards.len(), 2);
        assert!(cards[0].contains("p3") && cards[1].contains("p1"));
    }

    #[test]
    fn adjacent_cards_produce_a_link_and_group_colour() {
        let mut l = launcher();
        l.launch_app("p0", LaunchSource::Drawer);
        l.launch_app("p1", LaunchSource::Drawer);
        let r0 = l.cards[0].rect;
        l.cards[1].rect = Rect::new(r0.x_high() + l.cfg.snap_gap, r0.y, r0.w, r0.h);
        l.geometry_changed();
        l.camera = crate::workspace::Camera::centered_on(r0.center(), 1.0, l.viewport);
        let mut b = Vec::new();
        l.render(&mut b);
        let (c, k, _) = count(&b);
        assert_eq!((c, k), (2, 1));
        assert!(b[HEADER + 6] >= 0.0, "grouped card carries a group colour");
    }
}

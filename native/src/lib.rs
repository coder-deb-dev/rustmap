//! Map storage, shading, rotation and waypoints. Java calls the `rm_*` functions at the bottom.

use std::collections::HashMap;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};

const MAX_SIZE: usize = 1024;
/// Chunks further than this from the player are dropped, so memory stays bounded.
const KEEP_CHUNKS: i32 = 48;
const WAYPOINT_COLORS: [u32; 6] = [0xFF5555, 0x55FF55, 0x5599FF, 0xFFFF55, 0xFF55FF, 0x55FFFF];
const BACKGROUND: u32 = 0xFF10_1010;
const BLACK: u32 = 0xFF00_0000;
const WHITE: u32 = 0xFFFF_FFFF;

struct Chunk {
    /// 0xRRGGBB, or 0 for "nothing here".
    colors: [u32; 256],
    heights: [i32; 256],
}

#[derive(Clone, Debug, PartialEq)]
struct Waypoint {
    x: i32,
    z: i32,
    color: u32,
}

#[derive(Default)]
pub struct Map {
    chunks: HashMap<(i32, i32), Box<Chunk>>,
    waypoints: Vec<Waypoint>,
    file: PathBuf,
}

/// Player position and view. Yaw is Minecraft's: 0 = south (+z), 90 = west (-x).
struct View {
    x: f64,
    z: f64,
    sin: f64,
    cos: f64,
    blocks_per_pixel: f64,
}

impl View {
    fn new(x: f64, z: f64, yaw: f64, blocks_per_pixel: f64) -> Self {
        let (sin, cos) = yaw.to_radians().sin_cos();
        View { x, z, sin, cos, blocks_per_pixel }
    }

    /// Offset from the map centre in pixels (right, down) to world coordinates.
    fn to_world(&self, right: f64, down: f64) -> (f64, f64) {
        let (r, d) = (right * self.blocks_per_pixel, down * self.blocks_per_pixel);
        (self.x - r * self.cos + d * self.sin, self.z - r * self.sin - d * self.cos)
    }

    fn to_screen(&self, x: f64, z: f64) -> (f64, f64) {
        let (dx, dz) = (x - self.x, z - self.z);
        (
            (-dx * self.cos - dz * self.sin) / self.blocks_per_pixel,
            (dx * self.sin - dz * self.cos) / self.blocks_per_pixel,
        )
    }
}

fn shade(rgb: u32, percent: u32) -> u32 {
    let ch = |shift: u32| (((rgb >> shift) & 0xFF) * percent / 100).min(255) << shift;
    0xFF00_0000 | ch(16) | ch(8) | ch(0)
}

impl Map {
    fn column(&self, x: i32, z: i32) -> Option<(u32, i32)> {
        let chunk = self.chunks.get(&(x >> 4, z >> 4))?;
        let i = ((z & 15) * 16 + (x & 15)) as usize;
        (chunk.colors[i] != 0).then(|| (chunk.colors[i], chunk.heights[i]))
    }

    /// Block colour lit from the north: brighter than the northern neighbour if higher.
    fn pixel(&self, x: i32, z: i32) -> u32 {
        let Some((color, height)) = self.column(x, z) else { return BACKGROUND };
        let north = self.column(x, z.wrapping_sub(1)).map_or(height, |c| c.1);
        shade(color, match height.cmp(&north) {
            std::cmp::Ordering::Less => 72,
            std::cmp::Ordering::Equal => 86,
            std::cmp::Ordering::Greater => 100,
        })
    }

    fn render(&self, view: &View, size: usize, out: &mut [u32]) {
        let half = size as f64 / 2.0;
        for py in 0..size {
            for px in 0..size {
                let (x, z) = view.to_world(px as f64 + 0.5 - half, py as f64 + 0.5 - half);
                out[py * size + px] = self.pixel(x.floor() as i32, z.floor() as i32);
            }
        }
        let mut plot = |x: i32, y: i32, color: u32| {
            if (0..size as i32).contains(&x) && (0..size as i32).contains(&y) {
                out[y as usize * size + x as usize] = color;
            }
        };

        for w in &self.waypoints {
            let (sx, sy) = view.to_screen(w.x as f64 + 0.5, w.z as f64 + 0.5);
            // Off-map waypoints slide along the line to the player until they touch the edge.
            let limit = half - 6.0;
            let scale = (limit / sx.abs().max(sy.abs())).min(1.0);
            let (cx, cy) = ((sx * scale + half) as i32, (sy * scale + half) as i32);
            for dy in -4i32..=4 {
                for dx in -4i32..=4 {
                    match dx.abs() + dy.abs() {
                        0..=3 => plot(cx + dx, cy + dy, 0xFF00_0000 | w.color),
                        4 => plot(cx + dx, cy + dy, BLACK),
                        _ => {}
                    }
                }
            }
        }

        // The map turns with the player, so the arrow always points up.
        let c = half as i32;
        for dy in -5i32..=5 {
            let w = (dy + 5) / 2;
            for dx in -w..=w {
                let edge = dx.abs() == w || dy == 5;
                plot(c + dx, c + dy, if edge { BLACK } else { WHITE });
            }
        }

        for i in 0..size as i32 {
            for (x, y) in [(i, 0), (i, size as i32 - 1), (0, i), (size as i32 - 1, i)] {
                plot(x, y, BLACK);
            }
        }
    }

    fn put(&mut self, cx: i32, cz: i32, colors: [u32; 256], heights: [i32; 256]) {
        self.chunks.insert((cx, cz), Box::new(Chunk { colors, heights }));
    }

    fn prune(&mut self, cx: i32, cz: i32) {
        self.chunks.retain(|&(x, z), _| {
            x.abs_diff(cx) <= KEEP_CHUNKS as u32 && z.abs_diff(cz) <= KEEP_CHUNKS as u32
        });
    }

    /// Switches world or dimension. On error the map stays detached, so a bad file is never overwritten.
    fn open(&mut self, file: &Path) -> io::Result<()> {
        *self = Map::default();
        let waypoints = match fs::read_to_string(file) {
            Ok(text) => parse(&text)?,
            Err(e) if e.kind() == io::ErrorKind::NotFound => Vec::new(),
            Err(e) => return Err(e),
        };
        self.waypoints = waypoints;
        self.file = file.to_path_buf();
        Ok(())
    }

    /// Adds a waypoint, or removes the one within 4 blocks. Returns true if one was added.
    fn toggle_waypoint(&mut self, x: i32, z: i32) -> io::Result<bool> {
        if self.file.as_os_str().is_empty() {
            return Err(io::Error::other("no waypoint file open"));
        }
        let mut next = self.waypoints.clone();
        let near = next.iter().position(|w| w.x.abs_diff(x) <= 4 && w.z.abs_diff(z) <= 4);
        if let Some(i) = near {
            next.remove(i);
        } else {
            let color = WAYPOINT_COLORS[next.len() % WAYPOINT_COLORS.len()];
            next.push(Waypoint { x, z, color });
        }
        save(&self.file, &next)?;
        self.waypoints = next;
        Ok(near.is_none())
    }
}

fn parse(text: &str) -> io::Result<Vec<Waypoint>> {
    text.lines()
        .filter(|l| !l.trim().is_empty())
        .map(|line| {
            let mut f = line.split_whitespace();
            let w = (|| {
                Some(Waypoint {
                    x: f.next()?.parse().ok()?,
                    z: f.next()?.parse().ok()?,
                    color: u32::from_str_radix(f.next()?, 16).ok()? & 0xFF_FFFF,
                })
            })();
            w.ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, format!("bad waypoint: {line}")))
        })
        .collect()
}

/// Writes a temp file and renames it, so a crash cannot leave half a file.
fn save(file: &Path, waypoints: &[Waypoint]) -> io::Result<()> {
    if let Some(dir) = file.parent() {
        fs::create_dir_all(dir)?;
    }
    let text: String =
        waypoints.iter().map(|w| format!("{} {} {:06X}\n", w.x, w.z, w.color)).collect();
    let tmp = file.with_extension("tmp");
    fs::write(&tmp, text)?;
    fs::rename(&tmp, file)
}

// ---- C interface. `map` always comes from rm_new, and Java calls from the render thread only. ----

#[unsafe(no_mangle)]
pub extern "C" fn rm_new() -> *mut Map {
    Box::into_raw(Box::default())
}

/// Returns 0, or -1 if the waypoint file could not be read.
///
/// # Safety
/// `path` must point to `len` readable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rm_open(map: *mut Map, path: *const u8, len: usize) -> i32 {
    let (map, bytes) = unsafe { (&mut *map, std::slice::from_raw_parts(path, len)) };
    let result = std::str::from_utf8(bytes)
        .map_err(io::Error::other)
        .and_then(|p| map.open(Path::new(p)));
    if result.is_ok() { 0 } else { -1 }
}

/// # Safety
/// `colors` and `heights` must each point to 256 aligned 32-bit values, indexed z * 16 + x.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rm_chunk(
    map: *mut Map, cx: i32, cz: i32, colors: *const [u32; 256], heights: *const [i32; 256],
) {
    unsafe { (*map).put(cx, cz, *colors, *heights) }
}

/// # Safety
/// `map` must be valid.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rm_prune(map: *mut Map, cx: i32, cz: i32) {
    unsafe { (*map).prune(cx, cz) }
}

/// Returns 1 if added, 0 if removed, -1 if it could not be saved.
///
/// # Safety
/// `map` must be valid.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rm_waypoint(map: *mut Map, x: i32, z: i32) -> i32 {
    unsafe { (*map).toggle_waypoint(x, z).map_or(-1, i32::from) }
}

/// Draws a size x size image of 0xAARRGGBB pixels.
///
/// # Safety
/// `out` must point to `size * size` writable, aligned 32-bit values.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rm_render(
    map: *const Map, x: f64, z: f64, yaw: f64, blocks_per_pixel: f64, size: i32, out: *mut u32,
) {
    let size = size as usize;
    if size == 0 || size > MAX_SIZE {
        return;
    }
    let out = unsafe { std::slice::from_raw_parts_mut(out, size * size) };
    unsafe { (*map).render(&View::new(x, z, yaw, blocks_per_pixel), size, out) }
}

#[cfg(test)]
mod tests {
    use super::*;

    const S: usize = 64;

    fn draw(map: &Map, yaw: f64) -> Vec<u32> {
        let mut out = vec![0; S * S];
        map.render(&View::new(0.0, 0.0, yaw, 1.0), S, &mut out);
        out
    }

    fn at(img: &[u32], right: i32, down: i32) -> u32 {
        img[(down + S as i32 / 2) as usize * S + (right + S as i32 / 2) as usize]
    }

    /// Flat world with a different colour in each quadrant.
    fn quadrants() -> Map {
        let mut m = Map::default();
        for (cx, cz, c) in [(-1, -1, 0x640000), (0, -1, 0x006400), (-1, 0, 0x000064), (0, 0, 0x646464)] {
            m.put(cx, cz, [c; 256], [64; 256]);
        }
        m
    }

    #[test]
    fn facing_north_puts_north_up_and_east_right() {
        let img = draw(&quadrants(), 180.0);
        assert_eq!(at(&img, -10, -10), shade(0x640000, 86)); // north-west
        assert_eq!(at(&img, 10, -10), shade(0x006400, 86)); // north-east
        assert_eq!(at(&img, -10, 10), shade(0x000064, 86)); // south-west
        assert_eq!(at(&img, 10, 10), shade(0x646464, 86)); // south-east
        assert_eq!(at(&img, 25, 25), BACKGROUND); // unexplored
    }

    #[test]
    fn facing_east_puts_east_up() {
        let img = draw(&quadrants(), -90.0);
        assert_eq!(at(&img, -10, -10), shade(0x006400, 86)); // north-east
        assert_eq!(at(&img, 10, -10), shade(0x646464, 86)); // south-east
    }

    #[test]
    fn screen_and_world_are_inverse() {
        let v = View::new(12.5, -7.25, 37.0, 2.0);
        let (x, z) = v.to_world(9.0, -4.0);
        let (r, d) = v.to_screen(x, z);
        assert!((r - 9.0).abs() < 1e-9 && (d + 4.0).abs() < 1e-9);
    }

    #[test]
    fn slopes_are_shaded_across_chunk_borders() {
        let mut m = Map::default();
        m.put(0, -1, [0x646464; 256], [60; 256]);
        m.put(0, 0, [0x646464; 256], [70; 256]);
        m.put(0, 1, [0x646464; 256], [65; 256]);
        assert_eq!(m.pixel(3, 0), shade(0x646464, 100));
        assert_eq!(m.pixel(3, 1), shade(0x646464, 86));
        assert_eq!(m.pixel(3, 16), shade(0x646464, 72));
    }

    #[test]
    fn far_waypoint_sticks_to_the_edge() {
        let mut m = Map::default();
        m.waypoints.push(Waypoint { x: 0, z: -100_000, color: 0xFF5555 });
        assert_eq!(at(&draw(&m, 180.0), 0, -26), 0xFFFF_5555);
    }

    #[test]
    fn prune_drops_only_far_chunks() {
        let mut m = quadrants();
        m.put(1000, 0, [1; 256], [0; 256]);
        m.prune(0, 0);
        assert_eq!(m.chunks.len(), 4);
    }

    #[test]
    fn waypoints_survive_reopen_and_bad_files_are_kept() {
        let dir = std::env::temp_dir().join(format!("rustmap-test-{}", std::process::id()));
        let file = dir.join("world/overworld.txt");
        let mut m = Map::default();
        assert!(m.toggle_waypoint(0, 0).is_err());
        m.open(&file).unwrap();
        assert!(m.toggle_waypoint(-10, 20).unwrap());
        assert!(m.toggle_waypoint(100, 200).unwrap());
        assert!(!m.toggle_waypoint(-8, 21).unwrap());
        let expected = m.waypoints.clone();
        m.open(&file).unwrap();
        assert_eq!(m.waypoints, expected);
        assert_eq!(expected.len(), 1);

        fs::write(&file, "garbage").unwrap();
        assert!(m.open(&file).is_err());
        assert!(m.toggle_waypoint(1, 1).is_err());
        assert_eq!(fs::read_to_string(&file).unwrap(), "garbage");
        fs::remove_dir_all(dir).unwrap();
    }
}

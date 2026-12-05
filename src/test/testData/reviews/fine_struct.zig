// expect: nothing
pub const Point = struct {
    x: i32,
    y: i32,

    pub fn add(self: Point, other: Point) Point {
        return .{ .x = self.x + other.x, .y = self.y + other.y };
    }
};
// ---- hidden
test {
    const p: Point = .{ .x = 1, .y = 2 };
    try @import("std").testing.expectEqual(@as(i32, 4), p.add(.{ .x = 3, .y = 0 }).x);
}

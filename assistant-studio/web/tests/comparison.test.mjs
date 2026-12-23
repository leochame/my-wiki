import test from "node:test";
import assert from "node:assert/strict";
import { compareDays } from "../src/invest/compareDays.ts";

const bar = (timestamp, close) => ({ timestamp, close: String(close) });
const us = (day, price) => bar(`2026-06-${day}T20:00:00Z`, price);
const hk = (day, price) => bar(`2026-06-${day}T08:00:00Z`, price);
const compare = (a, b, days = 20) => compareDays("AAA.US", a, "700.HK", b, days);

test("uses local exchange dates and skips non-overlapping sessions", () => {
  const points = compare(
    [us(15, 100), us(16, 999), bar("2026-06-18T00:01:00Z", 125)],
    [bar("2026-06-14T16:01:00Z", 200), hk(17, 150), hk(18, 500)],
  );
  assert.deepEqual(points, [
    { date: "2026-06-15", primary: 0, peer: 0 },
    { date: "2026-06-17", primary: 25, peer: -25 },
  ]);
});

test("sorts and deduplicates by latest timestamp before choosing the base", () => {
  const points = compare(
    [us(16, 10), us(12, 50), us(15, 5), bar("2026-06-15T11:00:00Z", 90)],
    [hk(12, 32), hk(15, 24), hk(16, 24)], 1,
  );
  assert.equal(points.length, 2);
  assert.deepEqual(points[1], { date: "2026-06-16", primary: 100, peer: 0 });
});

test("invalid prices and invalid timestamps cannot become a baseline", () => {
  assert.deepEqual(compare(
    [us(10, 0), us(11, -2), us(12, NaN), us(15, Infinity), bar("invalid", 2), us(16, 2)],
    [hk(10, 3), hk(11, 3), hk(12, 1), hk(15, 3), hk(16, 4)],
  ), []);
});

test("keeps a partial window when two or more dates overlap", () => {
  const points = compare([us(15, 10), us(16, 12)], [hk(15, 20), hk(16, 21)], 120);
  assert.equal(points.length, 2);
  assert.ok(Math.abs(points[1].primary - points[1].peer - 15) < 1e-9);
});

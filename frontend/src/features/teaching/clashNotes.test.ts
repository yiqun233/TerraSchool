import { expect, it } from "vitest";
import { storedClashNotes } from "./clashNotes";

it("把留痕冲突码翻成课表与列表共用的中文说明", () => {
  expect(storedClashNotes("TEACHER_DISTANCE_CLASH")).toEqual([
    "教师与上一节课之间通勤时间不足，教师未绑定",
  ]);
  expect(
    storedClashNotes("TEACHER_DISTANCE_CLASH;STUDENT_DISTANCE_CLASH"),
  ).toHaveLength(2);
  expect(storedClashNotes("ROOM_UNAVAILABLE")).toEqual([
    "教室该时段已被预订，请调整课次",
  ]);
});

it("没有留痕时返回空数组，未知冲突码原样保留", () => {
  expect(storedClashNotes(undefined)).toEqual([]);
  expect(storedClashNotes("")).toEqual([]);
  expect(storedClashNotes("NEW_CLASH_CODE")).toEqual(["NEW_CLASH_CODE"]);
});

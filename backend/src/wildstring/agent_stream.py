"""In-process assistant run events and bounded replay."""

import json
import time
from collections import deque
from threading import Condition

from fastapi.responses import StreamingResponse


def event_frame(event, data):
    return f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"


class RunEvents:
    def __init__(self, run_id, heartbeat):
        self.run_id = run_id
        self.heartbeat = heartbeat
        self.condition = Condition()
        self.buffer = deque(maxlen=99)
        self.started = None
        self.seq = 0
        self.finished_at = None
        self.steps = []

    def publish(self, event, *, steps=None, **data):
        with self.condition:
            if steps is not None:
                self.steps = steps
            self.seq += 1
            frame = (self.seq, event_frame(event, {"seq": self.seq, "run_id": self.run_id, **data}))
            if event == "run.started":
                self.started = frame
            else:
                self.buffer.append(frame)
            if event == "run.finished":
                self.finished_at = time.monotonic()
            self.condition.notify_all()

    def snapshot(self):
        with self.condition:
            return self.steps

    def frames(self, after_seq=0):
        while True:
            with self.condition:
                self.condition.wait_for(
                    lambda cursor=after_seq: self.seq > cursor or self.finished_at is not None,
                    timeout=self.heartbeat,
                )
                frames = [(seq, frame) for seq, frame in self.buffer if seq > after_seq]
                if self.started is not None and self.started[0] > after_seq:
                    frames.insert(0, self.started)
                finished = self.finished_at is not None
            for seq, frame in frames:
                after_seq = seq
                yield frame
            if finished:
                break
            if not frames:
                yield ": ping\n\n"


class RunEventBroker:
    def __init__(self, heartbeat=15.0, retention=300.0):
        self.heartbeat = heartbeat
        self.retention = retention
        self.condition = Condition()
        self.runs = {}

    def _prune(self):
        cutoff = time.monotonic() - self.retention
        finished = sorted(
            (run.finished_at, key) for key, run in self.runs.items() if run.finished_at is not None
        )
        for index, (ended, key) in enumerate(finished):
            if ended <= cutoff or index < len(finished) - 100:
                del self.runs[key]

    def start(self, run_id):
        with self.condition:
            self._prune()
            run = RunEvents(run_id, self.heartbeat)
            self.runs[run_id] = run
            return run

    def get(self, run_id):
        with self.condition:
            self._prune()
            return self.runs.get(run_id)


def event_response(frames):
    return StreamingResponse(
        frames,
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )


class RunTimeline:
    def __init__(self, events):
        self.events = events
        self.steps = []
        self.next_id = 0

    def start(self, kind, **fields):
        from wildstring.library.repository import now

        self.next_id += 1
        step = {
            "id": str(self.next_id),
            "kind": kind,
            "status": "running",
            "started_at": now(),
            **fields,
        }
        self.update(step)
        return step, time.monotonic()

    def finish(self, entry, **fields):
        step, started = entry
        self.update(
            step
            | {
                "status": "error" if fields.get("error_code") else "done",
                "elapsed_ms": round((time.monotonic() - started) * 1000),
                **fields,
            }
        )

    def update(self, step, *, thought=False):
        steps = list(self.steps)
        for index, previous in enumerate(steps):
            if previous["id"] == step["id"]:
                steps[index] = step
                break
        else:
            steps.append(step)
        while len(steps) > 48 or len(json.dumps(steps, ensure_ascii=False).encode()) > 16384:
            index = next(
                (
                    i
                    for i in range(1, len(steps) - 1)
                    if steps[i]["status"] != "error" and not steps[i].get("draft_id")
                ),
                1,
            )
            steps.pop(index)
        self.steps = steps
        if thought:
            self.events.publish(
                "thought",
                steps=steps,
                step_id=step["id"],
                text=step["summary"],
            )
        else:
            self.events.publish("step", steps=steps, step=step)

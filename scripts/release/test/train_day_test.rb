#   ruby scripts/release/test/train_day_test.rb
require "minitest/autorun"
require "time"
require_relative "../train_day"

# The nightly train (release-train.yml) is a cron at 23:00 UTC on the train
# day. GitHub starts scheduled runs late (#714: a Sunday 23:00 run started at
# 02:24 UTC on Monday), so the day is judged from the time the run was
# scheduled for: the UTC day of now minus 23 hours, which is the schedule's
# hour, not the run's. A dispatch always runs.
class TrainDayTest < Minitest::Test
  def utc(text) = Time.iso8601(text)

  def judged(now, event: "schedule", train_day: "1")
    TrainDay.run?(event: event, train_day: train_day, now: utc(now))
  end

  def test_the_scheduled_time_on_the_train_day_runs
    assert judged("2026-11-09T23:00:00Z") # a Monday
  end

  def test_a_run_started_past_midnight_still_counts_as_the_monday_it_was_scheduled_for
    assert judged("2026-11-10T02:24:00Z"), "the Monday 23:00 run, started at 02:24 on Tuesday (#714)"
  end

  def test_a_run_started_eight_hours_late_still_counts_as_the_monday_it_was_scheduled_for
    assert judged("2026-11-24T06:47:00Z"), "the Monday 23:00 run, started at 06:47 on Tuesday (#1050)"
  end

  def test_one_minute_before_the_next_slot_is_still_monday
    assert judged("2026-11-24T22:59:00Z"), "22:59 Tuesday is 23:59 less 24h: still the Monday slot"
  end

  def test_the_next_slot_is_tuesday
    refute judged("2026-11-24T23:00:00Z"), "Tuesday's own 23:00 slot"
  end

  def test_a_scheduled_run_on_a_non_train_day_does_not_run
    refute judged("2026-11-11T23:00:00Z"), "a Wednesday"
    refute judged("2026-11-08T23:00:00Z"), "the Sunday before"
  end

  def test_a_dispatch_runs_on_any_day
    assert judged("2026-11-11T14:00:00Z", event: "workflow_dispatch"), "dispatch bypasses the day"
  end

  def test_the_train_day_is_read_as_an_iso_weekday
    assert judged("2026-11-14T23:00:00Z", train_day: "6"), "Saturday when the train day is 6"
    refute judged("2026-11-09T23:00:00Z", train_day: "6")
    assert judged("2026-11-15T23:00:00Z", train_day: "7"), "Sunday is 7, not 0"
  end

  def test_a_train_day_outside_one_to_seven_is_refused
    assert_raises(ArgumentError) { judged("2026-11-09T23:00:00Z", train_day: "0") }
    assert_raises(ArgumentError) { judged("2026-11-09T23:00:00Z", train_day: "monday") }
  end

  def test_the_command_line_prints_true_or_false
    out = `ruby #{File.expand_path("../train_day.rb", __dir__)} workflow_dispatch 1`.strip
    assert_equal "true", out
  end

  # The scheduled date is the slot's own UTC day: the missed-cut check reads it
  # once per run (release-train.yml), so it must not move with the wall clock.
  def scheduled(now) = TrainDay.scheduled_date(now: utc(now))

  def test_the_scheduled_date_just_before_the_next_slot_is_the_slot_day
    assert_equal "2026-11-23", scheduled("2026-11-24T22:59:00Z")
  end

  def test_the_scheduled_date_at_the_slot_is_that_day
    assert_equal "2026-11-24", scheduled("2026-11-24T23:00:00Z")
  end

  def test_a_run_started_nearly_a_day_late_is_still_its_slot_day
    assert_equal "2026-11-24", scheduled("2026-11-25T22:59:00Z"), "the 24th's 23:00 slot, 23h59m before this start"
  end

  def test_the_decision_and_the_date_agree_for_the_same_instant
    now = utc("2026-11-24T06:47:00Z") # a Monday 23:00 run started on Tuesday
    assert TrainDay.run?(event: "schedule", train_day: "1", now: now)
    assert_equal "2026-11-23", TrainDay.scheduled_date(now: now)
  end

  def test_the_command_line_takes_the_clock_it_is_given
    script = File.expand_path("../train_day.rb", __dir__)
    epoch = utc("2026-11-24T22:59:00Z").to_i
    assert_equal "2026-11-23", `ruby #{script} --scheduled-date #{epoch}`.strip
    assert_equal "true", `ruby #{script} schedule 1 #{epoch}`.strip
  end
end

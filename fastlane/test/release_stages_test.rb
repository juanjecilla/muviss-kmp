require "minitest/autorun"
require "date"
require "json"
require "open3"
require "tmpdir"
require_relative "../release_stages"

class ReleaseStagesTest < Minitest::Test
  MONDAY = Date.new(2026, 10, 12)

  def test_beta_is_the_sunday_after_a_monday_cut
    assert_equal Date.new(2026, 10, 18), ReleaseStages.beta_on(MONDAY)
    assert_equal "Sunday", ReleaseStages.beta_on(MONDAY).strftime("%A")
  end

  def test_a_sunday_cut_still_gets_the_following_sunday
    assert_equal Date.new(2026, 10, 18), ReleaseStages.beta_on(Date.new(2026, 10, 11))
  end

  def test_production_is_a_week_after_the_beta_that_actually_happened
    assert_equal Date.new(2026, 10, 25), ReleaseStages.production_on(Date.new(2026, 10, 18))
    assert_equal Date.new(2026, 10, 26), ReleaseStages.production_on(Date.new(2026, 10, 19))
  end

  def test_a_beta_step_run_by_hand_early_in_the_week_counts_as_the_sunday_before
    assert_equal Date.new(2026, 10, 25), ReleaseStages.beta_done_day(Date.new(2026, 10, 26)) # Monday
    assert_equal Date.new(2026, 10, 25), ReleaseStages.beta_done_day(Date.new(2026, 10, 27)) # Tuesday
    assert_equal Date.new(2026, 11, 1), ReleaseStages.production_on(ReleaseStages.beta_done_day(Date.new(2026, 10, 26)))
  end

  def test_a_sunday_beta_step_and_a_late_week_one_keep_their_own_day
    assert_equal Date.new(2026, 10, 25), ReleaseStages.beta_done_day(Date.new(2026, 10, 25))
    assert_equal Date.new(2026, 10, 29), ReleaseStages.beta_done_day(Date.new(2026, 10, 29)) # Thursday
  end

  def test_schedule_names_the_three_dates
    assert_equal(
      { "cut_on" => "2026-10-12", "beta_on" => "2026-10-18", "production_on" => "2026-10-25" },
      ReleaseStages.schedule("2026-10-12"),
    )
  end

  def test_a_fresh_cut_is_internal_with_no_holds
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    assert_equal "internal", state["stage"]
    assert_equal [], state["holds"]
    assert_equal "2026-10-18", state["beta_on"]
    assert_nil state["rc_tag"]
  end

  def test_the_marker_round_trips_through_the_body
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    body = ReleaseStages.render(state)
    assert_equal state, ReleaseStages.parse(body)
    assert_equal "internal", ReleaseStages.stage_of(body)
  end

  def test_a_body_without_the_marker_has_no_state
    assert_nil ReleaseStages.parse("just a hand-written issue")
    assert_nil ReleaseStages.stage_of(nil)
  end

  def test_render_shows_the_schedule_the_holds_and_the_milestone
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state["holds"] = ["open PR #12 into release/1.1.0"]
    body = ReleaseStages.render(state)
    assert_includes body, "# Release 1.1.0"
    assert_includes body, "Milestone: `1.1.0`"
    assert_includes body, "| Open beta | 2026-10-18 | pending |"
    assert_includes body, "| Production (20%, then the daily ramp) | 2026-10-25 | pending |"
    assert_includes body, "- open PR #12 into release/1.1.0"
    assert_includes body, "Held:"
  end

  def test_render_marks_a_finished_step_with_its_date
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state.merge!("stage" => "beta", "beta_done_on" => "2026-10-18")
    body = ReleaseStages.render(state)
    assert_includes body, "| Internal (cut) | 2026-10-12 | done 2026-10-12 |"
    assert_includes body, "| Open beta | 2026-10-18 | current |"
    assert_includes body, "No holds."
  end

  def test_a_finished_release_shows_every_step_done
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state.merge!("stage" => "done", "beta_done_on" => "2026-10-18", "production_started_on" => "2026-10-25")
    body = ReleaseStages.render(state)
    assert_includes body, "| Production (20%, then the daily ramp) | 2026-10-25 | done 2026-10-25 |"
    # The Play table is the part this test is about; the iOS section that follows
    # has its own steps, which nothing has moved yet in this fixture.
    refute_includes body.split("iOS, the same three stages").first, "pending"
  end

  def test_the_train_holds_while_a_version_is_in_internal
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(ReleaseStages.new_state("1.1.0", "2026-10-12")) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_match(/1\.1\.0 still in internal/, plan["hold"])
    assert_equal [], plan["adopt"]
  end

  def test_the_train_cuts_once_the_open_version_is_in_beta
    state = ReleaseStages.new_state("1.1.0", "2026-10-12").merge("stage" => "beta")
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_nil plan["hold"]
    assert_equal({ "1.1.0" => "beta" }, plan["stages"])
  end

  def test_an_open_beta_and_a_held_internal_hold_together_on_the_internal_one
    beta = ReleaseStages.new_state("1.1.0", "2026-10-05").merge("stage" => "beta")
    internal = ReleaseStages.new_state("1.2.0", "2026-10-12")
    issues = [
      { "title" => "Release 1.1.0", "body" => ReleaseStages.render(beta) },
      { "title" => "Release 1.2.0", "body" => ReleaseStages.render(internal) },
    ]
    plan = ReleaseStages.plan(open: ["1.1.0", "1.2.0"], issues: issues)
    assert_match(/\A1\.2\.0 still in internal/, plan["hold"])
    refute_match(/1\.1\.0/, plan["hold"])
  end

  def test_a_branch_with_no_issue_is_adopted_and_counts_as_internal
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: [])
    assert_equal ["1.1.0"], plan["adopt"]
    assert_equal({ "1.1.0" => "internal" }, plan["stages"])
    assert_match(/1\.1\.0 still in internal/, plan["hold"])
  end

  def test_a_nearby_title_is_not_the_same_version
    state = ReleaseStages.new_state("1.1.0", "2026-10-12").merge("stage" => "beta")
    issues = [{ "title" => "Release 1.1.01", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_equal ["1.1.0"], plan["adopt"]
  end

  def test_a_hand_broken_marker_holds_the_train_and_names_the_issue
    broken = { "title" => "Release 1.1.0", "body" => "<!-- muviss-release: {\"version\":\"1.1.0\",\"stage\":\"beta\",} -->" }
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: [broken])
    assert_equal ["1.1.0"], plan["unreadable"]
    assert_includes plan["hold"], "Release 1.1.0"
    assert_empty plan["adopt"], "an unreadable issue must not be adopted as a second one"
  end

  # #1338: an impossible slot reads as no match in cut_in_slot, so the slot would look uncut. The train holds on it.
  def test_a_hand_edited_slot_that_is_not_a_date_holds_the_train_and_names_it
    state = ReleaseStages.new_state("1.1.0", "2026-10-12", slot: "2026-10-12").merge("stage" => "beta")
    state["slot"] = "2026-13-01"
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_equal ["1.1.0"], plan["unreadable"]
    assert_includes plan["hold"], "slot"
    assert_includes plan["hold"], "Release 1.1.0"
    assert_empty plan["adopt"]
  end

  # #1251: a version past internal whose marker has an impossible date is held by its promote step. The train names it too.
  def test_an_in_flight_version_with_an_impossible_date_holds_the_train_and_names_the_field
    state = ReleaseStages.new_state("1.1.0", "2026-10-12").merge("stage" => "beta")
    state["ios"]["ramp"]["paused_on"] = "2026-02-30"
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_equal ["1.1.0"], plan["unreadable_dates"]
    assert_includes plan["hold"], "Release 1.1.0"
    assert_includes plan["hold"], "ios.ramp.paused_on"
    assert_includes plan["hold"], "2026-02-30"
    assert_empty plan["unreadable"], "the marker parses: only its date does not read"
  end

  def test_a_date_both_tracks_read_is_named_once
    state = ReleaseStages.new_state("1.1.0", "2026-10-12").merge("stage" => "beta")
    state["beta_on"] = "2026-13-01"
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    hold = ReleaseStages.plan(open: ["1.1.0"], issues: issues)["hold"]
    assert_equal 1, hold.scan('beta_on "2026-13-01"').size
  end

  def test_a_play_date_in_flight_is_named_too
    state = ReleaseStages.new_state("1.1.0", "2026-10-12").merge("stage" => "production", "beta_done_on" => "2026-13-01")
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_equal ["1.1.0"], plan["unreadable_dates"]
    assert_includes plan["hold"], "beta_done_on"
  end

  # An internal version with a bad date is named in the hold too, beside its internal hold (#1251).
  def test_an_internal_version_with_an_impossible_date_names_the_field_too
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state["beta_on"] = "2026-13-01"
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_equal ["1.1.0"], plan["unreadable_dates"]
    assert_match(/\A1\.1\.0 still in internal/, plan["hold"])
    assert_includes plan["hold"], 'beta_on "2026-13-01"'
    assert_includes plan["hold"], "Release 1.1.0"
  end

  def test_an_in_flight_version_with_only_readable_or_absent_dates_does_not_hold_on_dates
    state = ReleaseStages.new_state("1.1.0", "2026-10-12").merge("stage" => "beta")
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_nil plan["hold"]
    assert_empty plan["unreadable_dates"]
  end

  def test_an_absent_or_readable_slot_does_not_hold_the_train
    readable = ReleaseStages.new_state("1.1.0", "2026-10-12", slot: "2026-10-12").merge("stage" => "beta")
    legacy = ReleaseStages.new_state("1.2.0", "2026-10-19").merge("stage" => "beta")
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(readable) },
              { "title" => "Release 1.2.0", "body" => ReleaseStages.render(legacy) }]
    plan = ReleaseStages.plan(open: ["1.1.0", "1.2.0"], issues: issues)
    assert_nil plan["hold"]
    assert_empty plan["unreadable"]
  end

  # Stuck-train case (iv), P3: a version retired without reaching production is done, not in internal or beta, so it
  # holds nothing. The cut that it was holding goes ahead on the next train run.
  def test_a_retired_version_no_longer_holds_the_next_cut
    state = ReleaseStages.new_state("1.1.0", "2026-10-12").merge("stage" => "done", "retired_in" => "1.2.0")
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: [], issues: issues)
    assert_nil plan["hold"]
  end

  def test_a_retired_version_whose_branch_is_still_listed_does_not_hold_either
    state = ReleaseStages.new_state("1.1.0", "2026-10-12").merge("stage" => "done", "retired_in" => "1.2.0")
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_nil plan["hold"]
  end

  # #1338: an impossible slot reads as no match in cut_in_slot, so the slot would look uncut. The train holds on it.
  def test_a_hand_edited_slot_that_is_not_a_date_holds_the_train_and_names_it
    state = ReleaseStages.new_state("1.1.0", "2026-10-12", slot: "2026-10-12").merge("stage" => "beta")
    state["slot"] = "2026-13-01"
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(state) }]
    plan = ReleaseStages.plan(open: ["1.1.0"], issues: issues)
    assert_equal ["1.1.0"], plan["unreadable"]
    assert_includes plan["hold"], "slot"
    assert_includes plan["hold"], "Release 1.1.0"
    assert_empty plan["adopt"]
  end

  def test_an_absent_or_readable_slot_does_not_hold_the_train
    readable = ReleaseStages.new_state("1.1.0", "2026-10-12", slot: "2026-10-12").merge("stage" => "beta")
    legacy = ReleaseStages.new_state("1.2.0", "2026-10-19").merge("stage" => "beta")
    issues = [{ "title" => "Release 1.1.0", "body" => ReleaseStages.render(readable) },
              { "title" => "Release 1.2.0", "body" => ReleaseStages.render(legacy) }]
    plan = ReleaseStages.plan(open: ["1.1.0", "1.2.0"], issues: issues)
    assert_nil plan["hold"]
    assert_empty plan["unreadable"]
  end

  def test_no_open_release_means_no_hold
    plan = ReleaseStages.plan(open: [], issues: [])
    assert_nil plan["hold"]
    assert_equal [], plan["adopt"]
  end

  def test_the_cli_plans_from_a_json_file
    path = File.join(Dir.tmpdir, "release-stages-#{$$}.json")
    File.write(path, JSON.generate("open" => ["1.1.0"], "issues" => []))
    out = `ruby #{File.expand_path("../release_stages.rb", __dir__)} plan #{path}`
    assert_equal ["1.1.0"], JSON.parse(out)["adopt"]
  ensure
    File.delete(path) if path && File.exist?(path)
  end

  # ADR 0033: markers written before iOS joined the train have no "ios" object.
  OLD_PLAY_ONLY_MARKER = '<!-- muviss-release: {"cut_on":"2026-09-07","beta_on":"2026-09-13","production_on":"2026-09-20",' \
    '"version":"1.0.0","stage":"beta","rc_tag":"v1.0.0-rc2","beta_done_on":"2026-09-13","production_started_on":null,' \
    '"completed_on":null,"holds":["open PR #9 into release/1.0.0"]} -->'

  def test_a_play_only_marker_still_parses_and_has_no_ios_track
    body = "#{OLD_PLAY_ONLY_MARKER}\n\n# Release 1.0.0\n"
    state = ReleaseStages.parse(body)
    assert_equal "beta", state["stage"]
    assert_equal "v1.0.0-rc2", state["rc_tag"]
    assert_nil ReleaseStages.ios_of(state)
    assert_equal "beta", ReleaseStages.stage_of(body)
  end

  def test_a_play_only_marker_renders_its_iOS_section_as_not_on_the_train
    body = ReleaseStages.render(ReleaseStages.parse(OLD_PLAY_ONLY_MARKER))
    assert_includes body, "iOS: not on this train (cut before ADR 0033)"
    assert_includes body, "Held:\n- open PR #9 into release/1.0.0"
    refute_includes body, "Held on iOS:"
  end

  def test_a_new_version_carries_an_ios_track_at_internal
    track = ReleaseStages.ios_of(ReleaseStages.new_state("1.1.0", "2026-10-12"))
    assert_equal "internal", track["stage"]
    assert_nil track["beta_done_on"]
    assert_equal [], track["holds"]
  end

  def test_an_ios_track_with_missing_keys_reads_with_defaults
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state["ios"] = { "stage" => "beta", "beta_done_on" => "2026-10-18" }
    track = ReleaseStages.ios_of(state)
    assert_equal "beta", track["stage"]
    assert_equal [], track["holds"]
    assert_equal 0, track["ramp"]["paused_days"]
  end

  def test_ios_holds_are_listed_apart_from_play_holds
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state["holds"] = ["open PR #12 into release/1.1.0"]
    state["ios"]["holds"] = ["Sentry: 2 new crash issue(s)"]
    body = ReleaseStages.render(state)
    assert_includes body, "Held:\n- open PR #12 into release/1.1.0"
    assert_includes body, "Held on iOS:\n- Sentry: 2 new crash issue(s)"
  end

  def test_the_ios_rows_name_the_beta_and_production_dates_once_they_happened
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state["ios"].merge!("stage" => "production", "rc_tag" => "v1.1.0-rc1", "beta_done_on" => "2026-10-18",
                        "production_started_on" => "2026-10-25")
    body = ReleaseStages.render(state)
    assert_includes body, "| App Store (7-day phased release) | 2026-10-25 | current |"
    assert_includes body, "| TestFlight external (Beta App Review) | 2026-10-18 | done 2026-10-18 |"
    assert_includes body, "Latest iOS RC: v1.1.0-rc1."
  end

  # ---- marker writes (#623) ----------------------------------------------

  # An issue body another writer changes: `after_write` runs after each write lands, before any read back.
  class MarkerIssue
    attr_accessor :body, :after_write, :writes

    def initialize(body)
      @body = body
      @writes = 0
    end

    def issue_body(_number) = @body

    def update_issue(_number, body)
      @writes += 1
      @body = body
      @after_write&.call(self)
    end
  end

  def base_state
    ReleaseStages.new_state("1.1.0", MONDAY.iso8601)
  end

  # The writer read base_state, then changed it to `mine`; the issue may have moved on since.
  def write(issue, mine, attempts: 3)
    ReleaseStages.write_marker(issue, 7, base: base_state, mine: mine, attempts: attempts)
  end

  def test_a_write_keeps_what_another_writer_changed_since_it_read
    issue = MarkerIssue.new(ReleaseStages.render(base_state.merge("stage" => "beta", "beta_done_on" => "2026-10-18")))
    mine = base_state.merge(ReleaseStages::IOS_KEY => ReleaseStages.new_ios_state.merge("testflight_rc" => "v1.1.0-rc3"))

    write(issue, mine)

    state = ReleaseStages.parse(issue.body)
    assert_equal "beta", state["stage"]
    assert_equal "2026-10-18", state["beta_done_on"]
    assert_equal "v1.1.0-rc3", state["ios"]["testflight_rc"]
  end

  def test_a_second_save_keeps_what_another_writer_added_before_the_first
    issue = MarkerIssue.new(ReleaseStages.render(base_state))
    record = { "number" => 7, "body" => issue.body }
    state = base_state.merge("holds" => ["a hold"])
    # Another writer lands between this writer's read and its first save.
    issue.body = ReleaseStages.render(base_state.merge("beta_done_on" => "2026-10-18"))

    ReleaseStages.save(issue, record, state)
    state["stage"] = "beta"
    ReleaseStages.save(issue, record, state)

    written = ReleaseStages.parse(issue.body)
    assert_equal "2026-10-18", written["beta_done_on"], "the second save does not undo it"
    assert_equal "beta", written["stage"]
    assert_equal ["a hold"], written["holds"]
  end

  def test_a_stale_writer_does_not_move_the_stage_back
    issue = MarkerIssue.new(ReleaseStages.render(base_state.merge("stage" => "production")))
    write(issue, base_state.merge("holds" => ["a hold"]))

    state = ReleaseStages.parse(issue.body)
    assert_equal "production", state["stage"]
    assert_equal ["a hold"], state["holds"], "its own change still lands"
  end

  def test_a_writer_that_moves_the_stage_forward_is_not_held_back_by_an_older_fresh_body
    issue = MarkerIssue.new(ReleaseStages.render(base_state))
    write(issue, base_state.merge("stage" => "beta"))

    assert_equal "beta", ReleaseStages.parse(issue.body)["stage"]
  end

  # #695: another record-rc run saves rc3 after this writer read the marker and before its save lands.
  def test_a_concurrent_writer_that_recorded_rc3_is_not_undone_by_a_save_of_rc2
    issue = MarkerIssue.new(ReleaseStages.render(base_state.merge("rc_tag" => "v1.1.0-rc3")))

    write(issue, base_state.merge("rc_tag" => "v1.1.0-rc2"))

    assert_equal "v1.1.0-rc3", ReleaseStages.parse(issue.body)["rc_tag"]
  end

  def test_a_concurrent_rc3_on_the_ios_track_is_not_undone_by_a_stale_rc2
    issue = MarkerIssue.new(ReleaseStages.render(base_state.merge(ReleaseStages::IOS_KEY => ReleaseStages.new_ios_state.merge("rc_tag" => "v1.1.0-rc3"))))
    mine = base_state.merge(ReleaseStages::IOS_KEY => ReleaseStages.new_ios_state.merge("rc_tag" => "v1.1.0-rc2"))

    write(issue, mine)

    assert_equal "v1.1.0-rc3", ReleaseStages.parse(issue.body)["ios"]["rc_tag"]
  end

  def test_a_save_of_rc2_lands_when_the_marker_has_an_older_candidate
    issue = MarkerIssue.new(ReleaseStages.render(base_state.merge("rc_tag" => "v1.1.0-rc1")))

    write(issue, base_state.merge("rc_tag" => "v1.1.0-rc2"))

    assert_equal "v1.1.0-rc2", ReleaseStages.parse(issue.body)["rc_tag"]
  end

  def test_a_late_testflight_record_does_not_replace_a_newer_rc
    fresh = base_state.merge(ReleaseStages::IOS_KEY => ReleaseStages.new_ios_state.merge("testflight_rc" => "v1.1.0-rc3"))
    issue = MarkerIssue.new(ReleaseStages.render(fresh))
    mine = base_state.merge(ReleaseStages::IOS_KEY => ReleaseStages.new_ios_state.merge("testflight_rc" => "v1.1.0-rc2"))

    write(issue, mine)

    assert_equal "v1.1.0-rc3", ReleaseStages.parse(issue.body)["ios"]["testflight_rc"]
  end

  def test_a_marker_with_no_ios_ramp_key_keeps_the_ramp_the_ramp_job_wrote
    # A hand-edited marker lacks the ramp object. Its defaults must not count as a change from this writer.
    lacking = base_state.merge(ReleaseStages::IOS_KEY => ReleaseStages.new_ios_state.tap { |t| t.delete("ramp") })
    paused = base_state.merge(ReleaseStages::IOS_KEY => ReleaseStages.new_ios_state.merge(
      "ramp" => { "phased_state" => "paused", "paused_by" => "brake", "paused_on" => "2026-10-20", "paused_days" => 0 },
    ))
    issue = MarkerIssue.new(ReleaseStages.render(paused))
    # The writer's track comes through ios_of, so its ramp is the default object rather than absent.
    mine = lacking.merge("holds" => ["x"], ReleaseStages::IOS_KEY => ReleaseStages.ios_of(lacking))

    ReleaseStages.write_marker(issue, 7, base: ReleaseStages.parse(ReleaseStages.render(lacking)), mine: mine)

    assert_equal "brake", ReleaseStages.parse(issue.body)["ios"]["ramp"]["paused_by"]
  end

  def test_a_write_overwritten_before_its_read_back_is_written_again
    issue = MarkerIssue.new(ReleaseStages.render(base_state))
    issue.after_write = lambda { |i|
      next unless i.writes == 1

      i.body = ReleaseStages.render(base_state.merge("holds" => ["a foreign hold"]))
    }

    write(issue, base_state.merge("stage" => "beta"))

    state = ReleaseStages.parse(issue.body)
    assert_equal 2, issue.writes
    assert_equal "beta", state["stage"]
    assert_equal ["a foreign hold"], state["holds"]
  end

  def test_a_write_that_never_lands_says_so_rather_than_claiming_success
    issue = MarkerIssue.new(ReleaseStages.render(base_state))
    issue.after_write = ->(i) { i.body = ReleaseStages.render(base_state.merge("holds" => ["again"])) }

    error = assert_raises(ReleaseStages::MarkerConflict) { write(issue, base_state.merge("stage" => "beta"), attempts: 2) }
    assert_includes error.message, "nothing was recorded"
    assert_equal 2, issue.writes
  end

  def test_the_marker_round_trips_with_the_ios_track
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state["ios"]["ramp"] = { "phased_state" => "PAUSED", "paused_by" => "gate", "paused_on" => "2026-10-26", "paused_days" => 3 }
    assert_equal state, ReleaseStages.parse(ReleaseStages.render(state))
    assert_includes ReleaseStages.render(state), "paused by gate since 2026-10-26 (3 of 30 paused days used)"
  end

  # #1169: a late scheduled run, or a manual dispatch, that starts after this slot was already cut. The cut
  # is the version whose release issue was cut on or after the slot's scheduled date.
  def release_issue(version, cut_on, stage: "internal")
    state = ReleaseStages.new_state(version, cut_on).merge("stage" => stage)
    { "title" => ReleaseStages.title(version), "body" => ReleaseStages.render(state) }
  end

  def test_a_late_run_after_a_manual_cut_finds_the_cut_of_its_slot
    # The 2026-11-30 23:00 slot; a manual cut on 12-01 at 08:58 UTC, the run starting at 11:31 UTC.
    issues = [release_issue("1.8.0", "2026-12-01")]
    assert_equal "1.8.0", ReleaseStages.cut_in_slot(issues: issues, slot: "2026-11-30")
  end

  def test_a_cut_on_the_slot_date_itself_is_this_slot_cut
    assert_equal "1.8.0", ReleaseStages.cut_in_slot(issues: [release_issue("1.8.0", "2026-11-30")], slot: "2026-11-30")
  end

  def test_last_weeks_version_still_in_internal_is_a_genuine_hold_not_this_slot
    # 1.7.0 was cut on the previous slot and is still in internal: the train must still hold and report it.
    issues = [release_issue("1.7.0", "2026-11-23")]
    assert_nil ReleaseStages.cut_in_slot(issues: issues, slot: "2026-11-30")
    assert_includes ReleaseStages.plan(open: ["1.7.0"], issues: issues)["hold"], "1.7.0 still in internal"
  end

  def test_the_newest_cut_is_named_when_a_slot_has_one_and_an_older_one_is_still_held
    issues = [release_issue("1.7.0", "2026-11-23"), release_issue("1.8.0", "2026-11-30")]
    assert_equal "1.8.0", ReleaseStages.cut_in_slot(issues: issues, slot: "2026-11-30")
  end

  def test_an_issue_without_a_readable_marker_is_not_a_cut
    issues = [{ "title" => "Release 9.9.9", "body" => "no marker here" },
              { "title" => "Release 9.9.8", "body" => "<!-- muviss-release: {broken -->" }]
    assert_nil ReleaseStages.cut_in_slot(issues: issues, slot: "2026-11-30")
  end

  def test_no_release_issues_means_no_cut_in_the_slot
    assert_nil ReleaseStages.cut_in_slot(issues: [], slot: "2026-11-30")
  end

  # A hand-edited marker with an impossible cut_on is valid JSON, so it gets past the parse rescue. It must
  # not fail the lookup for the whole train: that issue is skipped and a valid cut beside it still counts.
  def invalid_cut_issue(version, cut_on)
    state = ReleaseStages.new_state(version, "2026-11-23").merge("stage" => "internal", "cut_on" => cut_on)
    { "title" => ReleaseStages.title(version), "body" => ReleaseStages.render(state) }
  end

  def test_an_invalid_historical_cut_date_is_skipped_beside_a_valid_matching_cut
    issues = [invalid_cut_issue("1.7.0", "2026-13-01"), release_issue("1.8.0", "2026-12-01")]
    assert_equal "1.8.0", ReleaseStages.cut_in_slot(issues: issues, slot: "2026-11-30")
  end

  def test_an_invalid_historical_cut_date_alone_is_not_a_cut_and_does_not_raise
    assert_nil ReleaseStages.cut_in_slot(issues: [invalid_cut_issue("1.7.0", "2026-02-30")], slot: "2026-11-30")
  end

  def test_an_invalid_slot_argument_is_still_an_error
    assert_raises(Date::Error) { ReleaseStages.cut_in_slot(issues: [release_issue("1.8.0", "2026-12-01")], slot: "2026-13-01") }
  end

  def test_the_cli_names_the_cut_of_a_slot_from_a_json_file
    path = File.join(Dir.tmpdir, "cut-in-slot-#{Process.pid}.json")
    File.write(path, JSON.generate("issues" => [release_issue("1.8.0", "2026-12-01")]))
    script = File.expand_path("../release_stages.rb", __dir__)
    # The exit status is checked too: a failing run that prints nothing must not pass (#1231).
    out, err, status = Open3.capture3("ruby", script, "cut-in-slot", path, "2026-11-30")
    assert status.success?, err
    assert_equal "1.8.0\n", out
    out, err, status = Open3.capture3("ruby", script, "cut-in-slot", path, "2026-12-02")
    assert status.success?, err
    assert_equal "", out
  ensure
    File.delete(path) if path && File.exist?(path)
  end

  # #1231: every reader of a hand-edited marker date. marker_date is the shared reader; the readers above
  # and the ones in ios_train.rb and release_promote.rb use it. The render path must not raise on one.
  def test_marker_date_reads_a_real_date_and_nothing_else
    assert_equal Date.new(2026, 12, 6), ReleaseStages.marker_date("2026-12-06")
    assert_nil ReleaseStages.marker_date("2026-13-01")
    assert_nil ReleaseStages.marker_date("2026-02-30")
    assert_nil ReleaseStages.marker_date("")
    assert_nil ReleaseStages.marker_date(nil)
    assert_nil ReleaseStages.marker_date(20_261_206)
  end

  def test_the_render_path_shows_an_impossible_ios_beta_done_on_instead_of_raising
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state["ios"]["stage"] = "beta"
    state["ios"]["beta_done_on"] = "2026-13-01"
    body = ReleaseStages.render(state)
    assert_includes body, "unreadable beta_done_on \"2026-13-01\""
    assert_equal state, ReleaseStages.parse(body)
  end

  def test_unreadable_dates_names_each_impossible_date_and_ignores_absent_ones
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    assert_empty ReleaseStages.unreadable_dates(state, ReleaseStages::IOS_DATE_KEYS)
    assert_nil ReleaseStages.unreadable_dates_reason(state, ReleaseStages::IOS_DATE_KEYS)

    state["beta_on"] = "2026-13-01"
    state["ios"]["beta_done_on"] = "2026-02-30"
    state["ios"]["ramp"]["paused_on"] = "not a date"
    assert_equal ['beta_on "2026-13-01"', 'ios.beta_done_on "2026-02-30"', 'ios.ramp.paused_on "not a date"'],
                 ReleaseStages.unreadable_dates(state, ReleaseStages::IOS_DATE_KEYS)
    reason = ReleaseStages.unreadable_dates_reason(state, ReleaseStages::IOS_DATE_KEYS)
    assert_includes reason, "beta_on"
    assert_includes reason, "fix it so the train knows when this version is due"
  end

  # A date string longer than Ruby's parse limit raises a plain ArgumentError, not Date::Error. It is still
  # a marker that does not read, so it must not raise out of the hold check either.
  def test_a_date_string_too_long_to_parse_does_not_read_and_does_not_raise
    long = "2" * 200
    assert_nil ReleaseStages.marker_date(long)
    state = ReleaseStages.new_state("1.1.0", "2026-10-12")
    state["beta_on"] = long
    assert_equal ["beta_on #{long.inspect}"], ReleaseStages.unreadable_dates(state, ReleaseStages::PLAY_DATE_KEYS)
  end

  # The table: each track holds only on the date keys its own decision reads, and on nothing else.
  # Rows are dotted paths into the marker; the columns say whether Play and iOS read that key.
  def test_each_track_holds_only_on_the_dates_it_reads
    table = {
      "beta_on" => { play: true, ios: true },
      "beta_done_on" => { play: true, ios: false },
      "ios.beta_done_on" => { play: false, ios: true },
      "ios.ramp.paused_on" => { play: false, ios: true },
      "cut_on" => { play: false, ios: false },
      "ios.production_started_on" => { play: false, ios: false },
    }
    bad_values = ["2026-13-01", false, "2" * 200]
    tracks = { play: ReleaseStages::PLAY_DATE_KEYS, ios: ReleaseStages::IOS_DATE_KEYS }
    table.each do |path, reads|
      tracks.each do |track, keys|
        bad_values.each do |bad|
          state = ReleaseStages.new_state("1.1.0", "2026-10-12")
          parts = path.split(".")
          owner = parts[0...-1].reduce(state) { |node, key| node[key] }
          owner[parts.last] = bad
          reason = ReleaseStages.unreadable_dates_reason(state, keys)
          msg = "#{track} with #{path}=#{bad.inspect}"
          if reads.fetch(track)
            refute_nil reason, "#{msg} should hold"
          else
            assert_nil reason, "#{msg} should not hold"
          end
        end
      end
    end
  end

  # #1249, #1178, #1250 (the slot record). A new release issue records the slot it was cut for, and an adopted
  # one (a branch made by hand, or one the train found without its issue) records that it was adopted. Only an
  # issue that records this exact slot, and was not adopted, is that slot's cut. An issue without a slot
  # field (written before this) keeps the cut_on rule. A release branch whose first commit records its slot
  # (Muviss-Release-Slot) is that slot's cut even when its issue was never created (a retry, #1250).
  def slot_issue(version, cut_on, slot, adopted: false)
    state = ReleaseStages.new_state(version, cut_on, slot: slot, adopted: adopted)
    { "title" => ReleaseStages.title(version), "body" => ReleaseStages.render(state) }
  end

  def test_a_new_state_records_its_slot_and_an_adoption
    state = ReleaseStages.new_state("1.9.0", "2026-12-07", slot: "2026-12-07")
    assert_equal "2026-12-07", state["slot"]
    refute state.key?("adopted")
    adopted = ReleaseStages.new_state("1.8.0", "2026-12-01", adopted: true)
    assert_equal true, adopted["adopted"]
    refute adopted.key?("slot")
    assert_equal adopted, ReleaseStages.parse(ReleaseStages.render(adopted))
    assert_equal state, ReleaseStages.parse(ReleaseStages.render(state))
  end

  def test_1249_an_issue_cut_later_for_another_slot_is_not_this_slots_cut
    # Cut for the 11-23 slot; a manual cut on 12-01 gives it a cut_on after 11-30. Its slot says it is not 11-30's.
    issues = [slot_issue("1.7.0", "2026-12-01", "2026-11-23")]
    assert_nil ReleaseStages.cut_in_slot(issues: issues, slot: "2026-11-30")
    assert_includes ReleaseStages.plan(open: ["1.7.0"], issues: issues)["hold"], "1.7.0 still in internal"
  end

  def test_1249_an_issue_that_records_this_slot_is_its_cut_whatever_its_cut_on
    issues = [slot_issue("1.8.0", "2026-12-01", "2026-11-30")]
    assert_equal "1.8.0", ReleaseStages.cut_in_slot(issues: issues, slot: "2026-11-30")
  end

  def test_1178_an_adopted_issue_is_not_a_cut_so_its_hold_is_reported_again
    # A branch made by hand on the slot's day is adopted with that day as cut_on. Its first run reports the hold;
    # a later run for the same slot must not read the adopted issue as the slot's cut and exit quietly.
    issues = [slot_issue("1.8.0", "2026-11-30", nil, adopted: true)]
    assert_nil ReleaseStages.cut_in_slot(issues: issues, slot: "2026-11-30")
    assert_includes ReleaseStages.plan(open: ["1.8.0"], issues: issues)["hold"], "1.8.0 still in internal"
    assert_nil ReleaseStages.cut_in_slot(issues: [slot_issue("1.8.0", "2026-11-30", "2026-11-30", adopted: true)],
                                         slot: "2026-11-30")
  end

  def test_1250_a_branch_that_records_this_slot_is_its_cut_when_its_issue_never_landed
    assert_equal "1.9.0", ReleaseStages.cut_in_slot(issues: [], slot: "2026-12-07", branch_slots: { "1.9.0" => "2026-12-07" })
  end

  def test_1250_a_branch_that_records_another_slot_is_not_this_slots_cut
    assert_nil ReleaseStages.cut_in_slot(issues: [], slot: "2026-12-07", branch_slots: { "1.9.0" => "2026-11-30" })
  end

  def test_1250_the_cli_reads_the_branch_slots_from_the_input_file
    path = File.join(Dir.tmpdir, "cut-in-slot-branches-#{Process.pid}.json")
    File.write(path, JSON.generate("issues" => [], "branches" => { "1.9.0" => "2026-12-07" }))
    script = File.expand_path("../release_stages.rb", __dir__)
    out, err, status = Open3.capture3("ruby", script, "cut-in-slot", path, "2026-12-07")
    assert status.success?, err
    assert_equal "1.9.0\n", out
  ensure
    File.delete(path) if path && File.exist?(path)
  end

  # The readers and writers of a marker that carries the new fields keep them: the iOS track, the promote
  # rewrite and the merge of two writers all go through the same hash, so an unknown key must survive each.
  def test_the_slot_and_adopted_fields_survive_a_rewrite_by_another_writer
    marker = base_state.merge("slot" => "2026-10-12", "adopted" => true)
    issue = MarkerIssue.new(ReleaseStages.render(marker))
    record = { "number" => 7, "body" => issue.body }
    state = ReleaseStages.parse(issue.body).merge("stage" => "beta", "beta_done_on" => "2026-10-18")
    ReleaseStages.save(issue, record, state)

    written = ReleaseStages.parse(issue.body)
    assert_equal "2026-10-12", written["slot"]
    assert_equal true, written["adopted"]
    assert_equal "beta", written["stage"]
    assert_equal "2026-10-12", state["slot"]
    assert_equal true, state["adopted"]
    assert_empty ReleaseStages.unreadable_dates(written, ReleaseStages::PLAY_DATE_KEYS + ReleaseStages::IOS_DATE_KEYS)
  end

  def test_the_iOS_track_reads_a_marker_with_the_new_fields
    marker = base_state.merge("slot" => "2026-10-12", "adopted" => true)
    assert_equal "internal", ReleaseStages.ios_of(marker)["stage"]
    assert_equal "internal", ReleaseStages.stage_of(ReleaseStages.render(marker))
  end
end

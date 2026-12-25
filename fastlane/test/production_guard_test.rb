# Table tests for fastlane/production_guard.rb (#1562): what a manual production change re-checks after its approval.
# Run: ruby fastlane/test/production_guard_test.rb
require "minitest/autorun"
require "json"
require "open3"
require "tmpdir"
require_relative "../production_guard"
require_relative "../play_target"

class ProductionGuardTest < Minitest::Test
  def state(newest: 1_080_002, staged: nil)
    { "newest" => newest, "staged" => staged }
  end

  def staged(codes: [1_070_102], status: "inProgress", fraction: 0.2)
    { "codes" => codes, "status" => status, "fraction" => fraction }
  end

  def refusal(before, after)
    ProductionGuard.refusal(before, after)
  end

  def test_an_unchanged_production_may_run
    s = state(staged: staged)
    assert_nil refusal(s, state(staged: staged))
  end

  def test_nothing_staged_and_nothing_changed_may_run
    assert_nil refusal(state, state)
  end

  def test_the_daily_ramp_moving_the_fraction_is_not_a_replacement
    assert_nil refusal(state(staged: staged(fraction: 0.2)), state(staged: staged(fraction: 0.5)))
  end

  def test_a_release_halted_since_the_dispatch_is_refused
    reason = refusal(state(staged: staged), state(staged: staged(status: "halted")))
    assert_match(/halted after the snapshot/, reason)
  end

  def test_a_release_already_halted_at_the_dispatch_is_not_a_halt_since_it
    s = state(staged: staged(status: "halted"))
    assert_nil refusal(s, state(staged: staged(status: "halted")))
  end

  def test_a_resumed_release_is_not_a_halt
    assert_nil refusal(state(staged: staged(status: "halted")), state(staged: staged(status: "inProgress")))
  end

  def test_a_different_release_staged_since_the_dispatch_is_refused
    reason = refusal(state(staged: staged(codes: [1_070_102])), state(staged: staged(codes: [1_080_002])))
    assert_match(/production changed after the snapshot/, reason)
  end

  def test_a_staged_release_that_completed_since_the_dispatch_is_refused
    reason = refusal(state(staged: staged), state(newest: 1_070_102, staged: nil))
    assert_match(/was newest 1080002, inProgress at 1070102, now newest 1070102, nothing staged/, reason)
  end

  def test_a_release_staged_where_nothing_was_is_refused
    reason = refusal(state, state(staged: staged))
    assert_match(/nothing staged/, reason)
  end

  def test_a_newer_release_on_production_is_refused_even_with_nothing_staged
    reason = refusal(state(newest: 1_070_102), state(newest: 1_080_002))
    assert_match(/production changed/, reason)
  end

  def test_a_halt_and_a_replacement_give_both_reasons
    reason = refusal(state(staged: staged(codes: [1_070_102])),
                     state(staged: staged(codes: [1_080_002], status: "halted")))
    assert_match(/halted after the snapshot; production changed/, reason)
  end

  def test_the_codes_compare_as_sets_not_in_their_order
    assert_nil refusal(state(staged: staged(codes: [1_070_102, 1_070_101])),
                       state(staged: staged(codes: [1_070_101, 1_070_102])))
  end

  # ---- a retry of a production upload accepts its own build (#1614) ----------------------------
  OWN = 1_090_002

  # What the first attempt of the upload saw: 1.7.1 staged over 1.8.0. The upload replaced it with OWN.
  def before_upload
    state(newest: 1_080_002, staged: staged(codes: [1_070_102]))
  end

  def own_refusal(after, own: OWN, before: before_upload)
    ProductionGuard.refusal(before, after, own: own)
  end

  OWN_STATES = {
    "staged" => { "newest" => OWN, "staged" => { "codes" => [OWN], "status" => "inProgress", "fraction" => 0.2 } },
    "staged_and_ramped" => { "newest" => OWN, "staged" => { "codes" => [OWN], "status" => "inProgress", "fraction" => 0.5 } },
    "completed" => { "newest" => OWN, "staged" => nil },
    "halted" => { "newest" => OWN, "staged" => { "codes" => [OWN], "status" => "halted", "fraction" => 0.2 } },
  }.freeze

  OWN_STATES.each do |name, after|
    define_method("test_an_upload_accepts_its_own_build_#{name}") do
      assert_nil own_refusal(after)
    end

    define_method("test_the_same_state_is_refused_without_the_own_build_#{name}") do
      assert_match(/production changed after the snapshot/, own_refusal(after, own: nil))
    end

    # Why accepting is safe: the upload lane does nothing on Play when production already holds the code.
    define_method("test_the_upload_lane_changes_nothing_on_an_accepted_state_#{name}") do
      codes = [after["newest"], *after.dig("staged", "codes")].uniq
      %w[release hotfix].each do |branch|
        decision = PlayTarget.decide(candidate: OWN, branch: branch, override: "production", fraction: 1.0,
                                     track_codes: { "beta" => [OWN], "production" => codes },
                                     production_staged: after.dig("staged", "fraction"))
        assert_equal :noop, decision[:action]
      end
    end
  end

  {
    "another_release" => { "newest" => 1_100_001, "staged" => { "codes" => [1_100_001], "status" => "inProgress" } },
    "another_rc_of_the_same_version" => { "newest" => OWN + 1, "staged" => { "codes" => [OWN + 1], "status" => "inProgress" } },
    "another_release_completed" => { "newest" => 1_100_001, "staged" => nil },
    "the_own_build_staged_under_a_newer_one" => { "newest" => 1_100_001, "staged" => { "codes" => [OWN], "status" => "inProgress" } },
    "the_own_build_newest_with_another_staged" => { "newest" => OWN, "staged" => { "codes" => [1_080_002], "status" => "inProgress" } },
    "the_own_build_staged_with_another_code" => { "newest" => OWN, "staged" => { "codes" => [1_080_002, OWN], "status" => "inProgress" } },
    "the_staged_release_gone" => { "newest" => 1_080_002, "staged" => nil },
    "an_emptied_track" => { "newest" => nil, "staged" => nil },
  }.each do |name, after|
    define_method("test_an_upload_still_refuses_#{name}") do
      assert_match(/production changed after the snapshot/, own_refusal(after))
    end
  end

  def test_an_upload_still_refuses_the_snapshotted_release_halted_since
    after = state(newest: 1_080_002, staged: staged(codes: [1_070_102], status: "halted"))
    assert_match(/halted after the snapshot/, own_refusal(after))
  end

  def test_an_upload_still_runs_on_an_unchanged_production
    assert_nil own_refusal(before_upload)
  end

  def test_the_command_accepts_the_own_build_and_says_so
    with_files(before_upload, OWN_STATES["staged"]) do |b, a|
      out, _err, status = run_guard("check", b, a, "--own", OWN.to_s)
      assert_equal 0, status.exitstatus
      assert_includes out, "production already holds #{OWN}"
      refute_includes out, "unchanged"
      _out, err, status = run_guard("check", b, a, "--own", (OWN + 1).to_s)
      assert_equal 1, status.exitstatus
      assert_includes err, "production changed after the snapshot"
    end
  end

  # A bad own code never reaches the comparison, and an unreadable state stays unreadable with one.
  def test_the_command_refuses_a_bad_own_code_with_exit_two
    with_files(before_upload, OWN_STATES["staged"]) do |b, a|
      [["--own"], ["--own", ""], ["--own", "v1.9.0-rc2"], ["--own", "1090002.0"], ["--own", "-1"], ["--other", OWN.to_s],
       ["--own", OWN.to_s, "extra"]].each do |extra|
        _out, err, status = run_guard("check", b, a, *extra)
        assert_equal 2, status.exitstatus, extra.inspect
        assert_includes err, "usage:"
      end
      File.write(a, '{"newest": 1090002}')
      _out, _err, status = run_guard("check", b, a, "--own", OWN.to_s)
      assert_equal 2, status.exitstatus
    end
  end

  # The command the workflow runs: exit 0 may run, 1 refused with the reason, 2 unreadable or usage.
  def run_guard(*args)
    script = File.expand_path("../production_guard.rb", __dir__)
    Open3.capture3("ruby", script, *args)
  end

  def with_files(before, after)
    Dir.mktmpdir do |dir|
      b = File.join(dir, "before.json")
      a = File.join(dir, "after.json")
      File.write(b, JSON.generate(before))
      File.write(a, JSON.generate(after))
      yield b, a
    end
  end

  def test_the_command_lets_an_unchanged_production_run
    with_files(state(staged: staged), state(staged: staged)) do |b, a|
      _out, _err, status = run_guard("check", b, a)
      assert_equal 0, status.exitstatus
    end
  end

  def test_the_command_refuses_a_halted_release_with_the_reason_and_exit_one
    with_files(state(staged: staged), state(staged: staged(status: "halted"))) do |b, a|
      _out, err, status = run_guard("check", b, a)
      assert_equal 1, status.exitstatus
      assert_includes err, "halted after the snapshot"
    end
  end

  def test_the_command_refuses_an_unreadable_state_with_exit_two
    with_files(state, state) do |b, _a|
      File.write(b, "not json")
      _out, err, status = run_guard("check", b, b)
      assert_equal 2, status.exitstatus
      assert_includes err, "could not read the production state"
    end
  end

  # Valid JSON that is not a state is unreadable too: exit 2, never the refusal's exit 1, and never a pass.
  def write_raw(dir, name, text)
    File.join(dir, name).tap { |path| File.write(path, text) }
  end

  ["[]", "null", "{}", '{"newest": 1}', '{"staged": null}', '{"newest": 1, "staged": []}',
   '{"newest": 1, "staged": {"status": "halted"}}',
   # Valid JSON with the keys but values of another type: each would raise or compare wrongly in refusal.
   '{"newest": 1, "staged": {"codes": [1, "2"], "status": "inProgress"}}',
   '{"newest": 1, "staged": {"codes": [null, 1], "status": "inProgress"}}',
   '{"newest": 1, "staged": {"codes": [{}, {}], "status": "inProgress"}}',
   '{"newest": 1, "staged": {"codes": [1.5], "status": "inProgress"}}',
   '{"newest": 1, "staged": {"codes": null, "status": "inProgress"}}',
   '{"newest": "1", "staged": null}',
   '{"newest": 1.0, "staged": null}',
   '{"newest": [1], "staged": null}',
   '{"newest": 1, "staged": {"codes": [1]}}',
   '{"newest": 1, "staged": {"codes": [1], "status": 5}}',
   '{"newest": 1, "staged": {"codes": [1], "status": null}}'].each_with_index do |text, i|
    define_method("test_the_command_treats_a_malformed_state_as_unreadable_#{i}") do
      Dir.mktmpdir do |dir|
        good = write_raw(dir, "good.json", JSON.generate(state))
        bad = write_raw(dir, "bad.json", text)
        [[bad, good], [good, bad]].each do |b, a|
          _out, err, status = run_guard("check", b, a)
          assert_equal 2, status.exitstatus, "#{text} as #{b == bad ? 'before' : 'after'}"
          assert_includes err, "could not read the production state"
        end
      end
    end
  end

  def test_an_empty_object_on_both_sides_does_not_pass
    Dir.mktmpdir do |dir|
      empty = write_raw(dir, "empty.json", "{}")
      _out, _err, status = run_guard("check", empty, empty)
      assert_equal 2, status.exitstatus
    end
  end

  def test_a_state_with_both_keys_is_readable
    assert ProductionGuard.readable?(state)
    assert ProductionGuard.readable?(state(newest: nil, staged: staged))
    assert ProductionGuard.readable?(state(staged: staged(codes: [], fraction: nil)))
  end

  # The same malformed value on both sides must not pass either: equal values compare equal in refusal.
  def test_a_malformed_value_on_both_sides_does_not_pass
    Dir.mktmpdir do |dir|
      bad = write_raw(dir, "bad.json", '{"newest": "1", "staged": {"codes": ["1"], "status": "inProgress"}}')
      _out, err, status = run_guard("check", bad, bad)
      assert_equal 2, status.exitstatus
      assert_includes err, "could not read the production state"
    end
  end

  def test_the_command_refuses_a_usage_error_with_exit_two
    _out, _err, status = run_guard("check", "only-one")
    assert_equal 2, status.exitstatus
  end
end

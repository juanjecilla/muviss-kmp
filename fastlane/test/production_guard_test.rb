# Table tests for fastlane/production_guard.rb (#1562): what a manual production change re-checks after its approval.
# Run: ruby fastlane/test/production_guard_test.rb
require "minitest/autorun"
require "json"
require "open3"
require "tmpdir"
require_relative "../production_guard"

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
    assert_match(/halted after the dispatch/, reason)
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
    assert_match(/production changed after the dispatch/, reason)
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
    assert_match(/halted after the dispatch; production changed/, reason)
  end

  def test_the_codes_compare_as_sets_not_in_their_order
    assert_nil refusal(state(staged: staged(codes: [1_070_102, 1_070_101])),
                       state(staged: staged(codes: [1_070_101, 1_070_102])))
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
      assert_includes err, "halted after the dispatch"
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

  def test_the_command_refuses_a_usage_error_with_exit_two
    _out, _err, status = run_guard("check", "only-one")
    assert_equal 2, status.exitstatus
  end
end

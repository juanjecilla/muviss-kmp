require "minitest/autorun"
require "json"
require "stringio"
require "tmpdir"
require "yaml"
require_relative "../approval_halt"

# An approved release.yml promotion is refused when the staged release was halted after its approval (owner, 2026-12-26).
class ApprovalHaltTest < Minitest::Test
  APPROVED = "2026-12-23T08:44:52Z".freeze
  RUN = 500
  JOB = 9001

  def state(status, codes = [1_080_002])
    { "newest" => codes&.max, "staged" => status && { "codes" => codes, "status" => status, "fraction" => 0.2 } }
  end

  def job(completed, name: "promote-ungated", runner: 7, conclusion: "success")
    { "name" => name, "runner_id" => runner, "completed_at" => completed, "conclusion" => conclusion }
  end

  def halt_run(id, title: "Play promote: halt", updated: "2026-12-23T10:00:00Z", status: "completed")
    { "id" => id, "display_title" => title, "updated_at" => updated, "status" => status }
  end

  # gh as the check calls it. `runs` are play-promote.yml's, `jobs` theirs by run id; `fail` makes a matching call fail.
  def gh(runs: [], jobs: {}, statuses: nil, fail: nil, calls: [])
    statuses ||= [["success", "2026-12-23T08:44:57Z"], ["in_progress", "2026-12-23T08:44:54Z"], ["queued", APPROVED],
                  ["waiting", "2026-12-22T23:52:49Z"]].map do |state, at|
      { "state" => state, "created_at" => at, "log_url" => "https://github.com/o/r/actions/runs/#{RUN}/job/#{JOB}" }
    end
    other = [{ "state" => "queued", "created_at" => "2026-12-20T00:00:00Z", "log_url" => "https://github.com/o/r/actions/runs/#{RUN}/job/1" }]
    lambda do |*args|
      path = args.find { |a| a.start_with?("repos/") }
      calls << path
      next ["", 1] if fail && path.include?(fail)

      rows = case path
             when %r{runs/#{RUN}/attempts/2/jobs} then [{ "id" => JOB, "name" => "approve-production" }, { "id" => 3, "name" => "tag" }]
             when %r{deployments/11/statuses} then other
             when %r{deployments/12/statuses} then statuses
             when %r{deployments\?environment=production} then [{ "id" => 11 }, { "id" => 12 }]
             when %r{workflows/play-promote.yml/runs} then runs
             when %r{runs/(\d+)/jobs\?filter=all} then jobs.fetch(Regexp.last_match(1).to_i)
             else flunk("unexpected call #{path}")
             end
      [rows.map { |row| JSON.generate(row) }.join("\n"), 0]
    end
  end

  def check(before, now, **github)
    err = StringIO.new
    out = StringIO.new
    Dir.mktmpdir do |dir|
      paths = [before, now].each_with_index.map do |value, index|
        File.join(dir, index.to_s).tap { |path| File.write(path, value.is_a?(String) ? value : JSON.generate(value)) }
      end
      code = ApprovalHalt::Cli.run(*paths, repo: "o/r", run_id: RUN.to_s, attempt: "2", gh: gh(**github), out: out, err: err)
      return [code, err.string]
    end
  end

  def test_nothing_halted_now_goes_ahead_and_asks_github_nothing
    calls = []
    [state("inProgress"), state(nil, nil), state("inProgress", [1_090_001])].each do |now|
      [state("inProgress"), state("halted"), state(nil, nil)].each do |before|
        assert_equal 0, check(before, now, calls: calls).first
      end
    end
    assert_empty calls
  end

  def test_a_halt_seen_only_after_the_approval_is_refused
    [state("inProgress"), state(nil, nil), state("halted", [1_070_001])].each do |before|
      code, err = check(before, state("halted"))
      assert_equal 1, code, before.inspect
      assert_includes err, "approve-production"
      assert_includes err, "halted after"
    end
  end

  def test_a_hotfix_approved_after_the_halt_ships
    before_approval = { 1 => [job("2026-12-23T08:44:51Z")] }
    assert_equal 0, check(state("halted"), state("halted"), runs: [halt_run(1)], jobs: before_approval).first
    # Halted in the Play Console, or by a run older than the approval: nothing says it came later.
    assert_equal 0, check(state("halted"), state("halted")).first
    assert_equal 0, check(state("halted"), state("halted"), runs: [halt_run(1, updated: "2026-12-20T00:00:00Z")]).first
  end

  # The baseline is read a little after the approval. A halt that lands in between is in the baseline already, and only
  # its own time tells that it came later.
  def test_a_halt_that_landed_between_the_approval_and_the_baseline_read_is_refused
    [APPROVED, "2026-12-23T08:45:10Z", nil].each do |completed|
      code, err = check(state("halted"), state("halted"), runs: [halt_run(1)], jobs: { 1 => [job(completed)] })
      assert_equal 1, code, completed.inspect
      assert_includes err, "halted after"
    end
  end

  def test_a_failed_or_rerun_halt_after_the_approval_counts_and_one_that_never_began_does_not
    late = "2026-12-23T08:45:10Z"
    early = "2026-12-01T00:00:00Z"
    refused = [[job(late, conclusion: "failure")], [job(early), job(late)]]
    refused.each { |jobs| assert_equal 1, check(state("halted"), state("halted"), runs: [halt_run(1)], jobs: { 1 => jobs }).first }
    [[job(late, runner: nil, conclusion: "cancelled")], [job(late, runner: 0, conclusion: "skipped")]].each do |jobs|
      assert_equal 0, check(state("halted"), state("halted"), runs: [halt_run(1)], jobs: { 1 => jobs }).first
    end
  end

  def test_other_actions_do_not_count_and_an_unnamed_run_does
    late = { 1 => [job("2026-12-23T08:45:10Z")] }
    %w[promote rollout resume upload].each do |action|
      assert_equal 0, check(state("halted"), state("halted"), runs: [halt_run(1, title: "Play promote: #{action}")], jobs: late).first
    end
    assert_equal 1, check(state("halted"), state("halted"), runs: [halt_run(1, title: "Play promote")], jobs: late).first
  end

  def test_an_unfinished_halt_run_is_read_whatever_its_update_time
    runs = [halt_run(1, updated: "2026-12-01T00:00:00Z", status: "in_progress")]
    assert_equal 1, check(state("halted"), state("halted"), runs: runs, jobs: { 1 => [job(nil)] }).first
  end

  # Fail closed: a halted release whose halt cannot be placed before the approval is not replaced.
  def test_an_order_that_cannot_be_read_is_refused
    runs = { runs: [halt_run(1)], jobs: { 1 => [job("2026-12-23T08:44:51Z")] } }
    ["attempts/2/jobs", "deployments?", "deployments/12/statuses", "play-promote.yml/runs", "runs/1/jobs"].each do |call|
      code, err = check(state("halted"), state("halted"), **runs, fail: call)
      assert_equal 2, code, call
      assert_includes err, "not run"
    end
    assert_equal 2, check(state("halted"), state("halted"), **runs, statuses: []).first, "no approval time"
    assert_equal 2, check(state("halted"), state("halted"), runs: [halt_run(1, updated: "soon")]).first
    assert_equal 2, check(state("halted"), state("halted"), runs: [halt_run(1)], jobs: { 1 => [job("soon")] }).first
  end

  def test_a_state_that_cannot_be_read_is_refused
    ["", "{", "[]", "{}", '{"newest":1}'].each do |bad|
      assert_equal 2, check(bad, state("inProgress")).first, "baseline #{bad.inspect}"
      assert_equal 2, check(state("inProgress"), bad).first, "now #{bad.inspect}"
    end
  end

  # The titles are the only record of a run's action: the API returns no dispatch inputs.
  def test_the_play_promote_run_name_carries_the_action
    wf = YAML.load_file(File.expand_path("../../.github/workflows/play-promote.yml", __dir__))
    assert_equal "#{ApprovalHalt::TITLE}${{ inputs.action }}", wf["run-name"]
    options = wf.dig(true, "workflow_dispatch", "inputs", "action", "options")
    assert_equal options.sort, (ApprovalHalt::OTHER_ACTIONS + ["halt"]).sort
    assert wf["jobs"].key?(ApprovalHalt::HALT_JOB)
  end
end

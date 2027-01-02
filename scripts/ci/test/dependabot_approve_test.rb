# dependabot-approve.yml (#1385) approves a Dependabot PR once CI and PR guards are green for the tested
# commit. The race it closes: the required-checks lookup lists only the contexts that have already
# reported, so the approval has to wait for each workflow's own run for that commit, and the run it waits
# for must be one whose completion starts this workflow again (it passes the job's `if:`).
#
# The `if:` guard is evaluated by GitHub, so its clauses are pinned exactly. The Decide step is executed:
# its `run:` script runs under bash with a stubbed `gh` that answers with raw API JSON and applies the
# step's own `--jq` filters through the real jq, so every comparison in the script is what decides, and
# each case asserts both the decision (the `number=` output) and the exit status.
#
#   ruby scripts/ci/test/dependabot_approve_test.rb
#
# DEPENDABOT_APPROVE_WORKFLOW points the test at another copy of the workflow (for mutation checks).
require "minitest/autorun"
require "yaml"
require "date"
require "json"
require "tmpdir"
require "fileutils"
require "open3"

WORKFLOW = ENV.fetch("DEPENDABOT_APPROVE_WORKFLOW",
                     File.expand_path("../../../.github/workflows/dependabot-approve.yml", __dir__))
WORKFLOWS_DIR = File.expand_path("../../../.github/workflows", __dir__)
REPO = "owner/repo"
SHA = "a" * 40
BRANCH = "dependabot/gradle/develop/some-lib-1.2.3"
DEPENDABOT = "dependabot[bot]"

# The job's `if:`, one clause per line. A changed, dropped or added clause changes who can get an approval.
GATE = [
  "github.event.workflow_run.conclusion == 'success'",
  "github.event.workflow_run.event == 'pull_request'",
  "github.event.workflow_run.actor.login == 'dependabot[bot]'",
  "startsWith(github.event.workflow_run.head_branch, 'dependabot/')",
  "github.event.workflow_run.head_repository.full_name == github.repository"
].freeze

# The stub gh. It answers the four calls Decide makes from fixture JSON, emulates the runs endpoint's
# head_sha filter and nothing else (the event filter is left to the script's own select, so that select is
# what a test exercises; the query parameter is asserted on the call), applies `--jq` with the real jq,
# and fails loudly on any other call.
GH_STUB = <<~'RUBY'
  #!/usr/bin/env ruby
  require "json"
  require "open3"
  dir = ENV.fetch("STUB_DIR")
  File.open(File.join(dir, "calls.log"), "a") { |f| f.puts(ARGV.join(" ")) }
  fixture = JSON.parse(File.read(File.join(dir, "fixture.json")))
  args = ARGV.dup
  jq = (i = args.index("--jq")) && args[i + 1]
  field = ->(name) { (f = args.each_cons(2).find { |flag, v| %w[-f -F].include?(flag) && v.start_with?("#{name}=") }) && f[1].split("=", 2)[1] }
  emit = lambda do |value|
    text = JSON.generate(value)
    if jq
      out, err, status = Open3.capture3("jq", "-r", jq, stdin_data: text)
      warn err unless err.empty?
      exit status.exitstatus unless status.success?
      print out
    else
      puts text
    end
    exit 0
  end
  case args[0, 2]
  when %w[pr list] then emit.call(fixture.fetch("pr_list"))
  when %w[pr view] then emit.call({ "headRefOid" => fixture.fetch("head_now") })
  when %w[pr checks]
    checks = fixture.fetch("checks")
    if checks.is_a?(Hash)
      warn checks.fetch("stderr")
      exit 1
    end
    emit.call(checks.map { |bucket| { "bucket" => bucket } })
  end
  if args[0] == "api" && (path = args.find { |a| a.start_with?("repos/") }) &&
     (m = %r{\Arepos/[^/]+/[^/]+/actions/workflows/([^/]+)/runs\z}.match(path))
    workflow = m[1]
    if fixture.fetch("runs_fail", []).include?(workflow)
      warn "HTTP 502: Bad Gateway"
      exit 1
    end
    runs = fixture.fetch("runs").fetch(workflow, [])
    runs = runs.select { |r| r["head_sha"] == field.("head_sha") } if field.("head_sha")
    emit.call({ "total_count" => runs.size, "workflow_runs" => runs })
  end
  warn "unexpected gh call: #{ARGV.join(" ")}"
  exit 97
RUBY

class DependabotApproveTest < Minitest::Test
  def workflow
    @workflow ||= YAML.safe_load(File.read(WORKFLOW), permitted_classes: [Symbol, Date, Time], aliases: true)
  end

  def triggers
    workflow.fetch("on") { workflow.fetch(true) }
  end

  def job
    workflow.fetch("jobs").fetch("approve")
  end

  def decide_step
    job.fetch("steps").find { |step| step["id"] == "decide" }
  end

  # A workflow run as the runs endpoint returns it. `id` grows with creation, as run ids do.
  # `triggering_actor` differs from `actor` on a re-run: the job's `if:` reads `actor`, which a re-run keeps.
  def wf_run(id:, status: "completed", conclusion: "success", actor: DEPENDABOT, triggered_by: actor,
             event: "pull_request", head_sha: SHA, repo: REPO, created_at: "2027-01-01T10:00:00Z")
    { "id" => id, "status" => status, "conclusion" => (status == "completed" ? conclusion : nil),
      "event" => event, "actor" => { "login" => actor }, "triggering_actor" => { "login" => triggered_by },
      "head_sha" => head_sha, "head_repository" => { "full_name" => repo }, "created_at" => created_at }
  end

  def pr(number: 42, author: "app/dependabot", head: SHA, cross: false)
    { "number" => number, "author" => { "login" => author }, "headRefOid" => head, "isCrossRepository" => cross }
  end

  # Everything green: the PR Dependabot opened, both workflows' Dependabot runs succeeded, the checks pass.
  def green(**overrides)
    {
      "pr_list" => [pr],
      "runs" => { "ci.yml" => [wf_run(id: 100)], "pr-guards.yml" => [wf_run(id: 101)] },
      "checks" => %w[pass pass skipping],
      "head_now" => SHA
    }.merge(overrides.transform_keys(&:to_s))
  end

  Result = Struct.new(:ok, :exitstatus, :output, :outputs, :calls) do
    def approved? = outputs.include?("number=42")
  end

  def decide(fixture)
    Dir.mktmpdir do |tmp|
      bin = File.join(tmp, "bin")
      FileUtils.mkdir_p(bin)
      File.write(File.join(bin, "gh"), GH_STUB)
      File.chmod(0o755, File.join(bin, "gh"))
      File.write(File.join(tmp, "fixture.json"), JSON.generate(fixture))
      github_output = File.join(tmp, "github_output")
      File.write(github_output, "")
      env = {
        "PATH" => "#{bin}:#{ENV.fetch("PATH")}", "STUB_DIR" => tmp, "RUNNER_TEMP" => tmp,
        "GITHUB_OUTPUT" => github_output, "GH_TOKEN" => "stub", "GH_REPO" => REPO,
        "TESTED_SHA" => SHA, "BRANCH" => BRANCH
      }
      out, status = Open3.capture2e(env, "bash", "--noprofile", "--norc", "-e", "-c", decide_step.fetch("run"),
                                    chdir: tmp)
      calls = File.exist?(File.join(tmp, "calls.log")) ? File.readlines(File.join(tmp, "calls.log"), chomp: true) : []
      Result.new(status.success?, status.exitstatus, out, File.read(github_output), calls)
    end
  end

  def assert_approves(fixture)
    result = decide(fixture)
    assert_equal 0, result.exitstatus, result.output
    assert result.approved?, "expected an approval:\n#{result.output}"
    result
  end

  def assert_declines(fixture, reason)
    result = decide(fixture)
    assert_equal 0, result.exitstatus, "a decline is a clean exit:\n#{result.output}"
    refute result.approved?, "approved although #{reason}:\n#{result.output}"
    assert_empty result.outputs, "a decline writes no output"
    result
  end

  def assert_fails(fixture, reason)
    result = decide(fixture)
    assert_equal 1, result.exitstatus, "#{reason} must fail the run:\n#{result.output}"
    refute result.approved?
    result
  end

  # --- The gate GitHub evaluates ---

  def test_the_job_gate_is_exactly_the_dependabot_success_guard
    clauses = job.fetch("if").split("&&").map(&:strip)
    assert_equal GATE, clauses
  end

  def test_it_runs_on_the_completion_of_ci_and_pr_guards_which_the_lookup_names_by_file
    wr = triggers.fetch("workflow_run")
    assert_equal ["CI", "PR guards"], wr.fetch("workflows")
    assert_equal ["completed"], wr.fetch("types")
    names = %w[ci.yml pr-guards.yml].map do |file|
      YAML.safe_load(File.read(File.join(WORKFLOWS_DIR, file)), permitted_classes: [Symbol, Date, Time],
                                                                aliases: true).fetch("name")
    end
    assert_equal wr.fetch("workflows"), names, "the run lookup must read the workflows whose completion triggers it"
  end

  def test_the_job_can_read_actions_to_see_the_runs
    assert_equal "read", job.fetch("permissions").fetch("actions")
  end

  def test_the_approval_step_still_runs_only_after_a_decision_to_approve
    approve = job.fetch("steps").find { |step| step["name"] == "Approve as the approver App" }
    assert_equal "steps.decide.outputs.number != ''", approve.fetch("if")
    assert_equal "${{ github.event.workflow_run.head_sha }}", approve.fetch("env").fetch("TESTED_SHA")
  end

  def test_decide_reads_with_the_job_token_and_the_tested_commit
    env = decide_step.fetch("env")
    assert_equal "${{ github.token }}", env.fetch("GH_TOKEN")
    assert_equal "${{ github.event.workflow_run.head_sha }}", env.fetch("TESTED_SHA")
    assert_equal "${{ github.event.workflow_run.head_branch }}", env.fetch("BRANCH")
  end

  # --- Decide, executed ---

  def test_approves_when_both_dependabot_runs_and_the_required_checks_are_green
    result = assert_approves(green)
    # The PR list filters server-side, so the stub cannot check them by answering: the call is asserted.
    prs = result.calls.grep(/\Apr list /)
    assert_equal 1, prs.size, result.calls.inspect
    ["--head #{BRANCH}", "--base develop", "--state open"].each { |arg| assert_includes prs.first, arg }
    runs = result.calls.grep(/actions\/workflows/)
    assert_equal 2, runs.size, result.calls.inspect
    runs.each do |call|
      assert_includes call, "head_sha=#{SHA}"
      assert_includes call, "event=pull_request"
    end
  end

  def test_declines_when_a_workflow_has_no_run_for_the_commit
    assert_declines(green(runs: { "ci.yml" => [wf_run(id: 100)] }), "PR guards has no run")
    assert_declines(green(runs: { "pr-guards.yml" => [wf_run(id: 101)] }), "CI has no run")
  end

  def test_declines_a_run_for_another_commit
    other = { "ci.yml" => [wf_run(id: 100, head_sha: "b" * 40)], "pr-guards.yml" => [wf_run(id: 101)] }
    assert_declines(green(runs: other), "CI only ran on another commit")
  end

  def test_declines_while_a_run_is_pending
    pending = { "ci.yml" => [wf_run(id: 100, status: "in_progress")], "pr-guards.yml" => [wf_run(id: 101)] }
    assert_declines(green(runs: pending), "CI is still running")
    queued = { "ci.yml" => [wf_run(id: 100)], "pr-guards.yml" => [wf_run(id: 101, status: "queued")] }
    assert_declines(green(runs: queued), "PR guards is queued")
  end

  def test_declines_a_failed_or_cancelled_run
    %w[failure cancelled timed_out skipped neutral].each do |conclusion|
      runs = { "ci.yml" => [wf_run(id: 100, conclusion: conclusion)], "pr-guards.yml" => [wf_run(id: 101)] }
      assert_declines(green(runs: runs), "CI concluded #{conclusion}")
    end
  end

  def test_the_newest_dependabot_run_decides_not_an_older_green_one
    runs = { "ci.yml" => [wf_run(id: 100)],
             "pr-guards.yml" => [wf_run(id: 103, conclusion: "failure", created_at: "2027-01-01T10:05:00Z"),
                                 wf_run(id: 101)] }
    assert_declines(green(runs: runs), "the newest PR guards run failed")
    # Runs created in the same second (opened and labelled in one call) are ordered by id.
    tied = { "ci.yml" => [wf_run(id: 100)],
             "pr-guards.yml" => [wf_run(id: 102, status: "in_progress"), wf_run(id: 101)] }
    assert_declines(green(runs: tied), "the newest of two same-second runs is pending")
    # Whatever order the endpoint lists them in.
    oldest_first = { "ci.yml" => [wf_run(id: 100)],
                     "pr-guards.yml" => [wf_run(id: 101, conclusion: "failure"),
                                         wf_run(id: 103, created_at: "2027-01-01T10:05:00Z")] }
    assert_approves(green(runs: oldest_first))
  end

  # A maintainer re-running Dependabot's run (same run, a new attempt) changes only `triggering_actor`; it
  # keeps `actor`, so its completion passes the job's `if:` and it is still the run to read.
  def test_a_maintainers_rerun_of_dependabots_run_is_still_the_run_waited_on
    rerun = ->(**kw) { wf_run(id: 101, triggered_by: "maintainer", **kw) }
    assert_approves(green(runs: { "ci.yml" => [wf_run(id: 100)], "pr-guards.yml" => [rerun.call] }))
    assert_declines(green(runs: { "ci.yml" => [wf_run(id: 100)], "pr-guards.yml" => [rerun.call(status: "in_progress")] }),
                    "the re-run is still going")
  end

  # The review's scenario: Dependabot's PR guards run is green, a maintainer labels the PR, and that run is
  # still pending when CI completes. Its completion fails the actor guard and can never start this again,
  # so waiting for it would leave the PR unapproved. Dependabot's own run is the one to read.
  def test_a_pending_run_a_maintainer_started_is_not_the_run_waited_on
    runs = { "ci.yml" => [wf_run(id: 100)],
             "pr-guards.yml" => [wf_run(id: 105, status: "in_progress", actor: "maintainer",
                                     created_at: "2027-01-01T10:09:00Z"),
                                 wf_run(id: 101)] }
    assert_approves(green(runs: runs))
  end

  def test_a_green_run_a_maintainer_started_does_not_stand_in_for_dependabots
    runs = { "ci.yml" => [wf_run(id: 100)],
             "pr-guards.yml" => [wf_run(id: 105, actor: "maintainer", created_at: "2027-01-01T10:09:00Z"),
                                 wf_run(id: 101, status: "in_progress")] }
    assert_declines(green(runs: runs), "Dependabot's own PR guards run is pending")
    only_human = { "ci.yml" => [wf_run(id: 100, actor: "maintainer")], "pr-guards.yml" => [wf_run(id: 101)] }
    assert_declines(green(runs: only_human), "only a maintainer's CI run exists")
  end

  def test_runs_from_another_event_or_repository_do_not_count
    push = { "ci.yml" => [wf_run(id: 100, event: "push")], "pr-guards.yml" => [wf_run(id: 101)] }
    assert_declines(green(runs: push), "CI only ran on push")
    fork = { "ci.yml" => [wf_run(id: 100, repo: "someone/fork")], "pr-guards.yml" => [wf_run(id: 101)] }
    assert_declines(green(runs: fork), "CI only ran for a fork's head")
  end

  def test_an_unreadable_run_list_fails_the_run
    assert_fails(green(runs_fail: ["pr-guards.yml"]), "a run list that could not be read")
  end

  def test_declines_a_pr_that_dependabot_did_not_open_or_that_comes_from_a_fork
    assert_declines(green(pr_list: []), "there is no open PR")
    assert_declines(green(pr_list: [pr(author: "maintainer")]), "a person opened the PR")
    assert_declines(green(pr_list: [pr(cross: true)]), "the PR comes from a fork")
  end

  def test_declines_when_the_head_moved_before_or_while_the_checks_were_read
    assert_declines(green(pr_list: [pr(head: "c" * 40)]), "the PR moved before the run lookup")
    assert_declines(green(head_now: "c" * 40), "the PR moved while its checks were read")
  end

  def test_declines_unless_every_required_check_passed
    assert_declines(green(checks: %w[pass pending]), "a required check is pending")
    assert_declines(green(checks: %w[pass fail]), "a required check failed")
    assert_declines(green(checks: %w[pass cancel]), "a required check was cancelled")
    assert_declines(green(checks: []), "no required check has reported")
    assert_declines(green(checks: { "stderr" => "no required checks reported on the 'x' branch" }),
                    "gh reports no required checks yet")
  end

  def test_an_unreadable_checks_lookup_fails_the_run
    result = assert_fails(green(checks: { "stderr" => "HTTP 502: Bad Gateway" }), "a checks lookup that could not be read")
    assert_includes result.output, "::error::could not read the required checks of #42"
  end
end

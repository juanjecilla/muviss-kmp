require "minitest/autorun"
require "minitest/mock"
require "open3"
require "tmpdir"
require "yaml"
require_relative "../validate"
require_relative "../live"
require_relative "../needs_deploy"
require_relative "../hold"

ROOT = LineupValidator::ROOT

class LineupValidatorTest < Minitest::Test
  def errors_for(*shelves, sets: {})
    Dir.mktmpdir do |dir|
      sets.each do |path, body|
        FileUtils.mkdir_p(File.dirname(File.join(dir, path)))
        File.write(File.join(dir, path), JSON.generate(body))
      end
      File.write(File.join(dir, "v1.json"), JSON.generate("schemaVersion" => 1, "shelves" => shelves))
      LineupValidator.new.errors(File.join(dir, "v1.json"))
    end
  end

  def shelf(source, extra = {})
    { "id" => "a-shelf", "category" => "charts", "title" => { "en" => "A shelf" }, "source" => source }.merge(extra)
  end

  def chart(extra = {})
    shelf({ "kind" => "chart", "chart" => "top_rated", "mediaType" => "movie" }, extra)
  end

  def films(ids)
    ids.map { |id| { "mediaType" => "movie", "tmdbId" => id } }
  end

  def sample(name)
    LineupValidator.new.errors(File.join(ROOT, "docs/samples/lineup", name))
  end

  def test_the_samples_the_app_renders_whole_are_valid
    assert_equal [], sample("v1.json")
    assert_equal [], sample("edge/year-wrap.json")
  end

  def test_the_samples_the_app_has_to_skip_are_refused
    %w[unknown-kind invalid-shelves higher-major too-few-titles].each { |name| refute_empty sample("edge/#{name}.json"), name }
  end

  def test_a_file_that_is_not_json_is_refused
    Dir.mktmpdir do |dir|
      File.write(File.join(dir, "v1.json"), "{")
      assert_match(/is not JSON/, LineupValidator.new.errors(File.join(dir, "v1.json")).first)
    end
  end

  def test_a_repeated_id_is_refused
    assert_equal ['shelf id "a-shelf" is used twice'], errors_for(chart, chart)
  end

  def test_only_a_builtin_shelf_may_go_without_a_title
    assert_equal [], errors_for(shelf({ "kind" => "builtin", "name" => "forYou" }).except("title"))
    assert_equal ["a-shelf: needs a title"], errors_for(chart.except("title"))
  end

  def test_impossible_and_half_dates_are_refused
    assert_match(/not a real MM-DD/, errors_for(chart("activeFrom" => "02-30", "activeUntil" => "03-01", "yearly" => true)).first)
    assert_match(/not a real YYYY-MM-DD/, errors_for(chart("activeFrom" => "12-01")).first)
    assert_match(/yearly needs/, errors_for(chart("activeFrom" => "12-01", "yearly" => true)).first)
    assert_match(/before activeFrom/, errors_for(chart("activeFrom" => "2026-12-02", "activeUntil" => "2026-12-01")).first)
    assert_equal [], errors_for(chart("activeFrom" => "02-29", "activeUntil" => "03-01", "yearly" => true))
  end

  def test_a_chart_tmdb_does_not_have_for_the_type_is_refused
    assert_match(/no on_the_air chart for movie/, errors_for(shelf({ "kind" => "chart", "chart" => "on_the_air", "mediaType" => "movie" })).first)
    assert_match(/no upcoming chart for tv/, errors_for(shelf({ "kind" => "chart", "chart" => "upcoming", "mediaType" => "tv" })).first)
  end

  def test_a_misspelled_filter_is_refused
    assert_match(/unknown field "keywords"/, errors_for(shelf({ "kind" => "discover", "mediaType" => "movie", "filters" => { "keywords" => [1] } })).first)
  end

  def test_titles_come_from_items_or_a_set_never_both
    both = { "kind" => "titles", "items" => films(1..6), "setRef" => "sets/x.json" }
    assert_match(/either items or setRef/, errors_for(shelf(both)).first)
    assert_match(/either items or setRef/, errors_for(shelf({ "kind" => "titles" })).first)
    assert_match(/listed twice/, errors_for(shelf({ "kind" => "titles", "items" => films([1, 1, 2, 3, 4, 5]) })).first)
  end

  def test_a_set_has_to_exist_beside_the_file_and_be_valid
    set = shelf({ "kind" => "titles", "setRef" => "sets/x.json" })
    assert_match(/does not exist/, errors_for(set).first)
    assert_match(/missing "items"/, errors_for(set, sets: { "sets/x.json" => { "schemaVersion" => 1 } }).first)
    assert_equal [], errors_for(set, sets: { "sets/x.json" => { "schemaVersion" => 1, "items" => films(1..6) } })
    refute_empty errors_for(shelf({ "kind" => "titles", "setRef" => "../secrets.json" }))
  end

  def test_an_unsupported_schema_keyword_raises_rather_than_passing
    assert_raises(ArgumentError) { JsonSchema.new({ "maxLength" => 3 }).errors("four") }
  end
end

class LineupLiveCheckTest < Minitest::Test
  def errors(source, &answer)
    Dir.mktmpdir do |dir|
      file = File.join(dir, "v1.json")
      File.write(file, JSON.generate("shelves" => [{ "id" => "a", "source" => source }]))
      LineupLiveCheck.new(get: ->(path, query) { answer.call(path, query) }).errors(file)
    end
  end

  def test_an_id_tmdb_does_not_have_is_reported
    source = { "kind" => "titles", "items" => [{ "mediaType" => "movie", "tmdbId" => 1 }, { "mediaType" => "tv", "tmdbId" => 2 }] }
    assert_equal ["a: TMDB has no tv/2"], errors(source) { |path, _| {} if path == "movie/1" }
  end

  def set_check(size, gone:, &fails)
    items = (1..size).map { |id| { "mediaType" => "movie", "tmdbId" => id } }
    Dir.mktmpdir do |dir|
      FileUtils.mkdir_p(File.join(dir, "sets"))
      File.write(File.join(dir, "sets/x.json"), JSON.generate("items" => items))
      file = File.join(dir, "v1.json")
      File.write(file, JSON.generate("shelves" => [{ "id" => "a", "source" => { "kind" => "titles", "setRef" => "sets/x.json" } }]))
      check = LineupLiveCheck.new(get: lambda do |path, _|
        fails&.call(path)
        {} unless gone.include?(Integer(path.split("/").last))
      end)
      [check.errors(file), check.warnings]
    end
  end

  def test_a_few_titles_deleted_from_a_set_only_warn
    assert_equal [[], ["a: TMDB has no movie/3"]], set_check(12, gone: [3])
    found, warnings = set_check(100, gone: [1, 2, 3, 4, 5])
    assert_equal [[], 5], [found, warnings.length]
  end

  def test_too_many_deleted_titles_or_too_few_left_fail_the_set
    found, warnings = set_check(100, gone: (1..6).to_a)
    assert_equal ["a: TMDB has no movie/1", 6, []], [found.first, found.length, warnings]
    assert_equal ["a: TMDB has no movie/1", "a: 5 titles left, too few for a shelf"], set_check(6, gone: [1]).first
  end

  def test_an_abort_while_asking_about_a_set_stops_the_check
    asked = Queue.new
    stopped = capture_io do
      assert_raises(SystemExit) do
        set_check(1000, gone: []) do |path|
          asked << path
          abort "TMDB answered 401 for #{path}"
        end
      end
    end
    assert_includes stopped.last, "answered 401"
    assert_operator asked.length, :<=, LineupLiveCheck::WORKERS
  end

  def test_a_query_that_cannot_fill_a_shelf_is_reported
    source = { "kind" => "discover", "mediaType" => "movie", "filters" => { "keywordIds" => [7], "sort" => "rating" } }
    seen = nil
    found = errors(source) do |path, query|
      seen = query if path == "discover/movie"
      { "results" => [1, 2] }
    end
    assert_equal ["a: discover/movie returns 2 titles, too few for a shelf"], found
    assert_equal({ "sort_by" => "vote_average.desc", "with_keywords" => "7" }, seen)
  end
end

# The real fetch, with Net::HTTP stubbed: where the credential goes, and what a failure prints.
class LineupLiveFetchTest < Minitest::Test
  TOKEN = "sentinel-token-value"

  def run_check(*answers)
    requests = []
    pauses = []
    start = lambda do |host, _port, **_options, &block|
      http = Object.new
      http.define_singleton_method(:request) do |request|
        requests << [host, request.path, request["Authorization"]]
        answer = answers.length > 1 ? answers.shift : answers.first
        raise answer, "https://example.invalid/?secret=#{TOKEN}" if answer.is_a?(Class) && answer <= StandardError

        response = answer.new("1.1", "000", "")
        response.define_singleton_method(:body) { '{"results":[1,2,3,4,5,6]}' }
        response
      end
      block.call(http)
    end
    found = nil
    out, err = with_token do
      capture_io do
        Net::HTTP.stub(:start, start) do
          found = LineupLiveCheck.new(pause: ->(n) { pauses << n }).send(:fetch, "movie/popular", {})
        rescue SystemExit
          found = :aborted
        end
      end
    end
    [found, requests, out + err, pauses]
  end

  def with_token
    before = ENV.to_h.slice("TMDB_READ_TOKEN", "TMDB_API_KEY")
    ENV["TMDB_READ_TOKEN"] = TOKEN
    ENV.delete("TMDB_API_KEY")
    yield
  ensure
    ENV.delete("TMDB_READ_TOKEN")
    ENV.update(before)
  end

  def test_the_token_goes_in_the_header_and_nowhere_else
    found, requests, printed, = run_check(Net::HTTPOK)
    assert_equal 6, found["results"].length
    assert_equal [["api.themoviedb.org", "/3/movie/popular?", "Bearer #{TOKEN}"]], requests
    refute_includes printed, TOKEN
  end

  def test_a_failure_prints_neither_the_token_nor_the_exceptions_message
    [Net::HTTPUnauthorized, Net::HTTPInternalServerError, Net::ReadTimeout, SocketError].each do |answer|
      found, _, printed, = run_check(answer)
      assert_equal :aborted, found, answer
      refute_includes printed, TOKEN, answer
      refute_includes printed, "example.invalid", answer
    end
  end

  def test_a_busy_or_unreachable_tmdb_is_asked_again_and_a_refusal_is_not
    found, requests, _, pauses = run_check(Net::HTTPServiceUnavailable, Net::ReadTimeout, Net::HTTPOK)
    assert_equal [6, 3, [1, 2]], [found["results"].length, requests.length, pauses]
    assert_equal 3, run_check(Net::HTTPTooManyRequests)[1].length
    assert_equal 1, run_check(Net::HTTPUnauthorized)[1].length
  end
end

# The command deploy-pages.yml runs. It asks TMDB without judging the schema, which main may be behind on.
class LineupLiveCommandTest < Minitest::Test
  # From a copy of the scripts, so that a developer's local.properties never stands in for the secret.
  def command(lineup, env)
    Dir.mktmpdir do |dir|
      FileUtils.mkdir_p([File.join(dir, "scripts"), File.join(dir, "website")])
      FileUtils.cp_r(File.join(ROOT, "scripts/lineup"), File.join(dir, "scripts"))
      FileUtils.cp(File.join(ROOT, "website/lineup.schema.json"), File.join(dir, "website"))
      file = File.join(dir, "v1.json")
      File.write(file, JSON.generate(lineup))
      Open3.capture2e(env, "ruby", File.join(dir, "scripts/lineup/live.rb"), file)
    end
  end

  def test_a_source_this_checkout_does_not_know_is_not_refused
    output, status = command({ "schemaVersion" => 1, "shelves" => [{ "id" => "a", "source" => { "kind" => "newer" } }] }, {})
    assert status.success?, output
  end

  def test_an_empty_secret_does_not_pass
    lineup = { "shelves" => [{ "id" => "a", "source" => { "kind" => "person", "personId" => 1 } }] }
    output, status = command(lineup, { "TMDB_READ_TOKEN" => "", "TMDB_API_KEY" => nil })
    refute status.success?
    assert_match(/needs TMDB_READ_TOKEN/, output)
  end
end

class LineupHoldTest < Minitest::Test
  SERVED = { "v1.json" => '{"shelves":[{"source":{"setRef":"sets/x.json"}},{"source":{"setRef":"../../etc"}}]}', "sets/x.json" => '{"items":[]}' }.freeze

  def hold(served, main: true)
    Dir.mktmpdir do |dir|
      target, main_copy = File.join(dir, "site"), File.join(dir, "main")
      FileUtils.mkdir_p([target, *(main_copy if main)])
      File.write(File.join(target, "v1.json"), "develop")
      File.write(File.join(main_copy, "v1.json"), "main") if main
      LineupHold.call(target, main_copy, served)
      Dir.glob("**/*.json", base: target).sort.to_h { |path| [path, File.read(File.join(target, path))] }
    end
  end

  def test_the_served_lineup_and_its_sets_replace_the_refused_one
    assert_equal SERVED, hold(->(path) { SERVED[path] })
  end

  def test_mains_copy_goes_when_none_is_served_and_nothing_when_main_has_none
    assert_equal({ "v1.json" => "main" }, hold(->(_) {}))
    assert_equal({}, hold(->(_) {}, main: false))
  end

  def test_a_served_lineup_that_cannot_be_read_stops_the_deploy
    assert_raises(RuntimeError) { hold(->(_) { raise "v1.json answered 500" }) }
  end
end

class LineupDeployTest < Minitest::Test
  DATED_CHART = { "id" => "winter-chart", "activeFrom" => "12-01", "activeUntil" => "12-26", "yearly" => true, "source" => { "kind" => "chart" } }.freeze
  POPULAR = { "id" => "popular", "source" => { "kind" => "builtin" } }.freeze

  def reader(*shelves, sets: {})
    files = { "v1.json" => { "shelves" => shelves } }.merge(sets)
    ->(path) { files[path] }
  end

  def needed?(develop, served, day)
    LineupDeploy.needed?(develop, served, Date.iso8601(day))
  end

  def test_a_dated_shelf_waits_for_its_dates
    develop, served = reader(POPULAR, DATED_CHART), reader(POPULAR)
    refute needed?(develop, served, "2026-11-29")
    # The day before: 1 December has begun in UTC+14 by 10:00 UTC on the 30th.
    assert needed?(develop, served, "2026-11-30")
    assert needed?(develop, served, "2026-12-26")
    refute needed?(develop, served, "2026-12-27")
  end

  def test_a_published_shelf_needs_no_deploy_to_start_or_end
    same = reader(POPULAR, DATED_CHART)
    %w[2026-11-30 2026-12-01 2026-12-26 2026-12-27].each { |day| refute needed?(same, same, day), day }
  end

  def test_an_edit_to_an_undated_shelf_waits_for_the_manual_run
    refute needed?(reader(DATED_CHART), reader(POPULAR, DATED_CHART), "2026-12-10")
  end

  def test_a_dated_shelf_changed_or_dropped_while_on_show_is_due
    assert needed?(reader(DATED_CHART.merge("activeUntil" => "12-24")), reader(DATED_CHART), "2026-12-10")
    assert needed?(reader(POPULAR), reader(DATED_CHART), "2026-12-10")
  end

  def test_a_dated_shelfs_set_counts_as_part_of_it
    shelf = DATED_CHART.merge("source" => { "kind" => "titles", "setRef" => "sets/x.json" })
    assert needed?(reader(shelf, sets: { "sets/x.json" => { "items" => [1] } }), reader(shelf, sets: { "sets/x.json" => { "items" => [2] } }), "2026-12-10")
  end

  def test_nothing_published_yet_is_an_empty_lineup
    refute needed?(reader(POPULAR), ->(_) {}, "2026-12-10")
    assert needed?(reader(DATED_CHART), ->(_) {}, "2026-12-10")
  end

  def test_a_window_that_wraps_the_year_end
    shelf = { "activeFrom" => "12-28", "activeUntil" => "01-05", "yearly" => true }
    shown = %w[2026-12-27 2026-12-28 2027-01-05 2027-01-06].map { |day| LineupWindow.active?(shelf, Date.iso8601(day)) }
    assert_equal [false, true, true, false], shown
  end
end

class LineupOverlayTest < Minitest::Test
  def overlay
    Dir.mktmpdir do |dir|
      source, target = File.join(dir, "develop"), File.join(dir, "site")
      FileUtils.mkdir_p([source, target])
      File.write(File.join(source, "v1.json"), '{"from":"develop"}')
      File.write(File.join(target, "v1.json"), '{"from":"main"}')
      File.write(File.join(target, "gone.json"), "{}")
      yield source if block_given?
      _, status = Open3.capture2e(File.join(ROOT, "scripts/lineup/overlay.sh"), source, target)
      [status.success?, Dir.children(target).sort, File.read(File.join(target, "v1.json"))]
    end
  end

  def test_develops_copy_replaces_the_whole_directory
    assert_equal [true, ["v1.json"], '{"from":"develop"}'], overlay
  end

  def test_anything_but_json_files_stops_the_deploy_and_leaves_the_site_alone
    left_alone = [false, ["gone.json", "v1.json"], '{"from":"main"}']
    assert_equal(left_alone, overlay { |source| File.symlink("/etc/hosts", File.join(source, "x.json")) })
    assert_equal(left_alone, overlay { |source| File.write(File.join(source, "page.html"), "<p>") })
    assert_equal(left_alone, overlay { |source| File.write(File.join(source, "v1.json"), "{") })
    assert_equal(left_alone, overlay { |source| File.delete(File.join(source, "v1.json")) })
  end
end

# The shape of the two workflows is what keeps the write permission narrow and the rest of the site main's.
class LineupWorkflowsTest < Minitest::Test
  def workflow(name)
    YAML.safe_load(File.read(File.join(ROOT, ".github/workflows/#{name}")), permitted_classes: [Date, Time], aliases: true)
  end

  def triggers(doc)
    doc.fetch("on") { doc.fetch(true) }
  end

  def test_actions_write_belongs_to_the_dispatch_job_alone
    schedule = workflow("lineup-schedule.yml")
    assert_equal ["schedule"], triggers(schedule).keys
    assert_equal({}, schedule["permissions"])
    assert_equal({ "decide" => { "contents" => "read" }, "dispatch" => { "actions" => "write" } }, schedule["jobs"].transform_values { |job| job["permissions"] })
  end

  def test_the_dispatch_job_runs_one_command_and_no_repository_code
    job = workflow("lineup-schedule.yml").dig("jobs", "dispatch")
    assert_equal "needs.decide.outputs.deploy == 'true'", job["if"]
    assert_equal(['gh workflow run deploy-pages.yml --repo "$REPO" --ref main'], job["steps"].map { |step| step["run"] })
    assert_equal [nil], job["steps"].map { |step| step["uses"] }
  end

  def test_the_criterion_job_alone_may_write_and_only_contents
    criterion = workflow("lineup-criterion.yml")
    assert_equal %w[schedule workflow_dispatch], triggers(criterion).keys
    assert_equal({}, criterion["permissions"])
    assert_equal({ "refresh" => { "contents" => "write" } }, criterion["jobs"].transform_values { |job| job["permissions"] })
    refute_includes criterion.to_s, "secrets."
    refute_includes criterion.to_s, "pull-requests"
  end

  def test_the_overlay_runs_before_the_site_is_built
    deploy = workflow("deploy-pages.yml")
    assert_equal %w[push workflow_dispatch], triggers(deploy).keys
    names = deploy.dig("jobs", "build", "steps").map { |step| step["name"] }
    order = ["Overlay develop's Lineup", "Check the Lineup against TMDB", "Keep the served Lineup", "Install", "Build"]
    assert_equal order, names & order
    from_develop = deploy.dig("jobs", "build", "steps").select { |step| step.dig("with", "ref") == "develop" }
    assert_equal ["website/public/lineup"], from_develop.map { |step| step.dig("with", "sparse-checkout") }
  end

  def test_the_tmdb_secret_reaches_the_check_step_alone
    deploy = workflow("deploy-pages.yml")
    steps = deploy["jobs"].values.flat_map { |job| job["steps"] }
    holders = steps.select { |step| step.to_s.include?("secrets.") }
    assert_equal ["Check the Lineup against TMDB"], holders.map { |step| step["name"] }
    assert_equal({ "TMDB_READ_TOKEN" => "${{ secrets.TMDB_READ_TOKEN }}" }, holders.first["env"])
    refute_includes holders.first["run"], "TMDB"
    assert_equal 1, deploy.to_s.scan("secrets.").length
    %w[pr-guards.yml lineup-schedule.yml].each { |name| refute_includes workflow(name).to_s, "secrets.TMDB", name }
  end

  def test_a_lineup_held_back_turns_the_run_red_after_the_site_is_out
    deploy = workflow("deploy-pages.yml")
    assert_equal "${{ steps.lineup.outcome }}", deploy.dig("jobs", "build", "outputs", "lineup")
    job = deploy.dig("jobs", "lineup")
    assert_equal %w[build deploy], job["needs"]
    assert_equal "needs.build.outputs.lineup != 'success'", job["if"]
    assert_equal "steps.lineup.outcome != 'success'", deploy.dig("jobs", "build", "steps").find { |s| s["name"] == "Keep the served Lineup" }["if"]
  end
end

class LineupCriterionTest < Minitest::Test
  def row(qid, spine, movie: nil, tv: nil, classes: ["Q11424"])
    values = { "item" => "http://www.wikidata.org/entity/#{qid}", "spine" => spine.to_s, "movie" => movie&.to_s, "tv" => tv&.to_s,
               "classes" => classes.map { |c| "http://www.wikidata.org/entity/#{c}" }.join(" ") }
    values.compact.transform_values { |v| { "value" => v } }
  end

  # The items written, and whether the script succeeded. +held+ is the set already in the file.
  def generate(rows, held: nil)
    Dir.mktmpdir do |dir|
      input, output = File.join(dir, "response.json"), File.join(dir, "criterion.json")
      File.write(input, JSON.generate("results" => { "bindings" => rows }))
      File.write(output, JSON.generate("items" => held)) if held
      _, status = Open3.capture2e("python3", File.join(ROOT, "scripts/lineup/criterion.py"), "--input", input, "--output", output)
      [status.success?, File.file?(output) ? JSON.parse(File.read(output))["items"].map { |i| i.values_at("mediaType", "tmdbId", "spine") } : nil]
    end
  end

  def test_one_title_per_item_in_spine_order
    rows = [row("Q1", 10, movie: 5), row("Q2", 2, movie: 6, tv: 7), row("Q3", 3, tv: 8), row("Q4", 1, movie: 5)]
    assert_equal [true, [["movie", 5, 1], ["movie", 6, 2], ["tv", 8, 3]]], generate(rows)
  end

  def test_box_sets_are_left_out_and_a_film_or_a_series_that_is_also_a_set_is_not
    rows = [row("Q1", 1, classes: ["Q13593818"]), row("Q2", 2, movie: 2, classes: ["Q24856"]),
            row("Q3", 3, movie: 3, classes: ["Q24856", "Q11424"]), row("Q4", 4, tv: 4, classes: ["Q24856"])]
    assert_equal [true, [["movie", 3, 3], ["tv", 4, 4]]], generate(rows)
  end

  def test_an_empty_or_much_smaller_result_leaves_the_set_alone
    held = (1..10).map { |n| { "mediaType" => "movie", "tmdbId" => n, "spine" => n } }
    kept = held.map { |i| i.values_at("mediaType", "tmdbId", "spine") }
    assert_equal [false, nil], generate([])
    assert_equal [false, kept], generate([row("Q1", 1, movie: 1)], held: held)
  end
end

# The monthly job's script, against a local remote and a `gh` that must never be asked anything.
class LineupCriterionPrTest < Minitest::Test
  SET = "website/public/lineup/sets/criterion.json"
  BRANCH = "bot/criterion-set"
  GH = <<~SH
    #!/bin/bash
    echo "$*" >> "$GH_LOG"
    exit 0
  SH

  def git(dir, *args)
    out, status = Open3.capture2e("git", "-C", dir, "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "core.hooksPath=/dev/null", *args)
    assert status.success?, out
    out
  end

  def bindings(ids)
    rows = ids.map do |id|
      { "item" => "http://www.wikidata.org/entity/Q#{id}", "spine" => id.to_s, "movie" => id.to_s }.transform_values { |v| { "value" => v } }
    end
    JSON.generate("results" => { "bindings" => rows })
  end

  def setup
    @dir = Dir.mktmpdir
    @remote, @repo = File.join(@dir, "remote.git"), File.join(@dir, "repo")
    FileUtils.mkdir_p([File.join(@repo, "scripts"), File.join(@repo, "website/public/lineup/sets"), File.join(@dir, "bin")])
    FileUtils.cp_r(File.join(ROOT, "scripts/lineup"), File.join(@repo, "scripts"))
    FileUtils.cp(File.join(ROOT, "website/lineup.schema.json"), File.join(@repo, "website"))
    shelf = { "id" => "c", "category" => "editorial", "title" => { "en" => "C" }, "source" => { "kind" => "titles", "setRef" => "sets/criterion.json" } }
    File.write(File.join(@repo, "website/public/lineup/v1.json"), JSON.generate("schemaVersion" => 1, "shelves" => [shelf]))
    File.write(File.join(@dir, "bin/gh"), GH, perm: 0o755)
    File.write(File.join(@dir, "held.json"), bindings(1..10))
    system("python3", File.join(ROOT, "scripts/lineup/criterion.py"), "--input", File.join(@dir, "held.json"), "--output", File.join(@repo, SET), out: File::NULL)
    git(@dir, "init", "-q", "--bare", @remote)
    git(@dir, "init", "-q", "-b", "develop", @repo)
    git(@repo, "add", "-A")
    git(@repo, "commit", "-qm", "base")
    git(@repo, "remote", "add", "origin", @remote)
    git(@repo, "push", "-q", "origin", "develop")
  end

  def teardown
    FileUtils.rm_rf(@dir)
  end

  # Runs the job on a fresh develop checkout. Returns whether it passed and every call made to `gh` (there must be none).
  def run_job(response)
    git(@repo, "checkout", "-q", "-f", "develop")
    File.write(File.join(@dir, "response.json"), response)
    log = File.join(@dir, "gh.log")
    FileUtils.rm_f(log)
    summary = File.join(@dir, "summary.md")
    FileUtils.rm_f(summary)
    env = { "PATH" => "#{File.join(@dir, 'bin')}:#{ENV.fetch('PATH')}", "GH_LOG" => log, "GITHUB_REPOSITORY" => "example/muviss",
            "GITHUB_STEP_SUMMARY" => summary, "CRITERION" => "scripts/lineup/criterion.py --input #{File.join(@dir, 'response.json')}" }
    _, status = Open3.capture2e(env, File.join(@repo, "scripts/lineup/criterion_pr.sh"), chdir: @repo)
    asked = File.file?(log) ? File.readlines(log) : []
    [status.success?, asked]
  end

  def summary
    File.read(File.join(@dir, "summary.md"))
  end

  # The set file on the bot branch, or nil when the branch does not exist.
  def branch_items
    out, status = Open3.capture2e("git", "-C", @remote, "show", "#{BRANCH}:#{SET}")
    status.success? ? JSON.parse(out)["items"] : nil
  end

  def branch_commits
    out, status = Open3.capture2e("git", "-C", @remote, "rev-list", "--count", "develop..#{BRANCH}")
    status.success? ? out.to_i : nil
  end

  def test_an_unchanged_set_pushes_nothing_and_asks_gh_nothing
    assert_equal [true, []], run_job(bindings(1..10))
    assert_nil branch_commits
  end

  def test_a_changed_set_pushes_one_commit_on_develop_and_links_the_compare
    assert_equal [true, []], run_job(bindings(1..11))
    assert_equal 1, branch_commits
    assert_equal 11, branch_items.length
    assert_includes summary, "https://github.com/example/muviss/compare/develop...bot/criterion-set"
  end

  def test_a_later_change_replaces_the_branch_instead_of_stacking_on_it
    run_job(bindings(1..11))
    assert_equal [true, []], run_job(bindings(1..12))
    assert_equal 1, branch_commits
    assert_equal 12, branch_items.length
  end

  def test_a_set_that_matches_develop_again_deletes_the_branch
    run_job(bindings(1..11))
    assert_equal [true, []], run_job(bindings(1..10))
    assert_nil branch_commits
    assert_includes summary, "deleted bot/criterion-set"
  end

  def test_an_empty_cut_off_or_much_smaller_answer_fails_before_anything_is_pushed
    [bindings([]), bindings(1..8), bindings(1..20)[0, 200]].each do |response|
      assert_equal [false, []], run_job(response)
      assert_nil branch_commits
    end
  end
end

# frozen_string_literal: true

# `validate.sh --live`: asks TMDB whether what a Lineup names still exists, and whether each query fills a shelf.
# Run by hand (`validate.sh --live`, your own credential), and by deploy-pages.yml before it publishes, as
# `ruby live.rb FILE` with TMDB_READ_TOKEN only. That entry skips the schema: main's older validator must not judge a
# develop Lineup again (see overlay.sh). An error names the path and never the URL: the v3 key rides in the query.
require "json"
require "net/http"
require "uri"

class LineupLiveCheck
  BASE = "https://api.themoviedb.org/3"
  SORTS = { "rating" => "vote_average.desc", "popularity" => "popularity.desc" }.freeze
  ATTEMPTS = 3
  TIMEOUT_SECONDS = 15

  def initialize(get: nil, pause: ->(seconds) { sleep(seconds) })
    @get = get || method(:fetch)
    @pause = pause
  end

  def errors(file)
    JSON.parse(File.read(file))["shelves"].flat_map do |shelf|
      check(shelf, file).map { |e| "#{shelf['id']}: #{e}" }
    end
  end

  private

  def check(shelf, file)
    source = shelf["source"]
    case source["kind"]
    when "titles" then LineupValidator.items(source, file).flat_map { |i| missing("#{i['mediaType']}/#{i['tmdbId']}") }
    when "person" then missing("person/#{source['personId']}")
    when "tmdbCollection" then thin("collection/#{source['id']}", "parts")
    when "tmdbList" then thin("list/#{source['id']}", "items")
    when "chart" then thin(chart_path(source), "results")
    when "discover" then discover(shelf, source)
    else []
    end
  end

  def discover(shelf, source)
    filters = source["filters"]
    keywords = filters.fetch("keywordIds", []).flat_map { |id| missing("keyword/#{id}") }
    region = (shelf["regions"] || ["US"]).first
    keywords + thin("discover/#{source['mediaType']}", "results", query(filters, source["mediaType"], region))
  end

  def query(filters, type, region)
    date = type == "movie" ? "primary_release_date" : "first_air_date"
    {
      "sort_by" => SORTS.fetch(filters["sort"] || "popularity", "#{date}.desc"),
      "with_genres" => filters["genreIds"]&.join("|"),
      "with_keywords" => filters["keywordIds"]&.join("|"),
      "with_original_language" => filters["originalLanguage"],
      "#{date}.gte" => filters["releasedOnOrAfter"],
      "#{date}.lte" => filters["releasedOnOrBefore"],
      "vote_count.gte" => filters["minVoteCount"],
      "with_watch_providers" => filters["watchProviderIds"]&.join("|"),
      "watch_region" => (region if filters["watchProviderIds"]),
      "with_watch_monetization_types" => ("flatrate" if filters["watchProviderIds"]),
    }.compact
  end

  def chart_path(source)
    type = source["mediaType"]
    source["chart"].start_with?("trending_") ? "trending/#{type}/#{source['chart'].delete_prefix('trending_')}" : "#{type}/#{source['chart']}"
  end

  def missing(path)
    @get.call(path, {}) ? [] : ["TMDB has no #{path}"]
  end

  def thin(path, field, query = {})
    count = @get.call(path, query)&.fetch(field, nil)&.length
    return ["TMDB has no #{path}"] if count.nil?

    count < LineupValidator::MIN_TITLES ? ["#{path} returns #{count} titles, too few for a shelf"] : []
  end

  # The body, or nil for a 404. Anything else stops the check: it says nothing about the Lineup.
  def fetch(path, query)
    token, key = credential("TMDB_READ_TOKEN"), credential("TMDB_API_KEY")
    abort "--live needs TMDB_READ_TOKEN or TMDB_API_KEY" unless token || key
    uri = URI("#{BASE}/#{path}")
    uri.query = URI.encode_www_form(token ? query : query.merge("api_key" => key))
    response = ask(uri, token, path)
    return nil if response.is_a?(Net::HTTPNotFound)

    abort "TMDB answered #{response.code} for #{path}" unless response.is_a?(Net::HTTPSuccess)
    JSON.parse(response.body)
  end

  # A busy or unreachable TMDB is asked again. Only the class of a failure is printed, never its message.
  def ask(uri, token, path)
    request = Net::HTTP::Get.new(uri)
    request["Authorization"] = "Bearer #{token}" if token
    (1..ATTEMPTS).each do |attempt|
      response = Net::HTTP.start(uri.host, uri.port, use_ssl: true, open_timeout: TIMEOUT_SECONDS, read_timeout: TIMEOUT_SECONDS) do |http|
        http.request(request)
      end
      busy = response.is_a?(Net::HTTPTooManyRequests) || response.is_a?(Net::HTTPServerError)
      return response unless busy && attempt < ATTEMPTS

      @pause.call(attempt)
    rescue StandardError => e
      abort "TMDB could not be asked for #{path} (#{e.class})" if attempt == ATTEMPTS

      @pause.call(attempt)
    end
  end

  def credential(name)
    @properties ||= File.file?(properties_file) ? File.readlines(properties_file).filter_map { |l| l.strip.split("=", 2) if l.include?("=") }.to_h : {}
    [ENV[name], @properties[name]].map { |v| v.to_s.strip }.find { |v| !v.empty? }
  end

  def properties_file
    File.join(LineupValidator::ROOT, "local.properties")
  end
end

if $PROGRAM_NAME == __FILE__
  require_relative "validate"
  file = ARGV.fetch(0) { abort "usage: live.rb LINEUP_FILE" }
  found = LineupLiveCheck.new.errors(file)
  found.each { |e| puts "::error::#{file}: #{e}" }
  abort unless found.empty?

  puts "ok: #{file}"
end

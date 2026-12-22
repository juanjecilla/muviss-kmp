# frozen_string_literal: true

# `validate.sh --live`: asks TMDB whether what a Lineup names still exists, and whether each query fills a shelf.
# Run by hand, with your own credential; CI has none. An error names the path only: the v3 key rides in the query.
require "json"
require "net/http"
require "uri"

class LineupLiveCheck
  BASE = "https://api.themoviedb.org/3"
  SORTS = { "rating" => "vote_average.desc", "popularity" => "popularity.desc" }.freeze

  def initialize(get: nil)
    @get = get || method(:fetch)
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
    request = Net::HTTP::Get.new(uri)
    request["Authorization"] = "Bearer #{token}" if token
    response = Net::HTTP.start(uri.host, uri.port, use_ssl: true) { |http| http.request(request) }
    return nil if response.is_a?(Net::HTTPNotFound)

    abort "TMDB answered #{response.code} for #{path}" unless response.is_a?(Net::HTTPSuccess)
    JSON.parse(response.body)
  end

  def credential(name)
    @properties ||= File.file?(properties_file) ? File.readlines(properties_file).filter_map { |l| l.strip.split("=", 2) if l.include?("=") }.to_h : {}
    [ENV[name], @properties[name]].map { |v| v.to_s.strip }.find { |v| !v.empty? }
  end

  def properties_file
    File.join(LineupValidator::ROOT, "local.properties")
  end
end

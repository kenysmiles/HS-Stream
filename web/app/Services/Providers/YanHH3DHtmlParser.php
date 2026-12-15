<?php

declare(strict_types=1);

namespace App\Services\Providers;

use DOMDocument;
use DOMElement;
use DOMXPath;

/**
 * Exact PHP port of YanHH3DHtmlParser.kt & YanHH3DEpisodeText.kt.
 */
final class YanHH3DHtmlParser
{
    /**
     * @return array{items: array<int, array{title: string, url: string, posterUrl: ?string, badge: ?string}>, hasNext: bool}
     */
    public function parseCatalog(string $html, string $baseUrl): array
    {
        $xpath = $this->createXPath($html);
        $items = [];
        $seen = [];

        $cards = $xpath->query("//*[contains(concat(' ', normalize-space(@class), ' '), ' film_list-wrap ')]//*[contains(concat(' ', normalize-space(@class), ' '), ' flw-item ')]");
        if ($cards !== false) {
            foreach ($cards as $card) {
                if (! $card instanceof DOMElement) {
                    continue;
                }
                $link = $this->firstNode($xpath, ".//a[contains(concat(' ', normalize-space(@class), ' '), ' film-poster-ahref ') and @href]", $card);
                if (! $link instanceof DOMElement) {
                    continue;
                }

                $title = trim($link->getAttribute('title'));
                if ($title === '') {
                    $nameNode = $this->firstNode($xpath, ".//*[contains(concat(' ', normalize-space(@class), ' '), ' film-name ')]", $card);
                    $title = $nameNode ? trim($nameNode->textContent) : '';
                }
                $url = $this->resolveAttrUrl($link, 'href', $baseUrl);
                if ($title === '' || $url === '' || isset($seen[$url])) {
                    continue;
                }

                $img = $this->firstNode($xpath, ".//img[contains(concat(' ', normalize-space(@class), ' '), ' film-poster-img ')]", $card);
                $poster = null;
                if ($img instanceof DOMElement) {
                    $poster = $this->resolveAttrUrl($img, 'data-src', $baseUrl);
                    if ($poster === '') {
                        $poster = $this->resolveAttrUrl($img, 'src', $baseUrl);
                    }
                    if ($poster === '') {
                        $poster = null;
                    }
                }

                $badgeNode = $this->firstNode($xpath, ".//*[contains(concat(' ', normalize-space(@class), ' '), ' tick-rate ')]", $card);
                $badge = $badgeNode ? trim($badgeNode->textContent) : '';

                $seen[$url] = true;
                $items[] = [
                    'title' => $title,
                    'url' => $url,
                    'posterUrl' => $poster,
                    'badge' => $badge !== '' ? $badge : null,
                ];
            }
        }

        $nextNode = $this->firstNode($xpath, "//a[@rel='next' and @href]");

        return [
            'items' => $items,
            'hasNext' => $nextNode !== null,
        ];
    }

    /**
     * @return array{title: string, posterUrl: ?string, plot: ?string, watchUrl: ?string}
     */
    public function parseDetails(string $html, string $baseUrl): array
    {
        $xpath = $this->createXPath($html);

        $titleNode = $this->firstNode($xpath, "//h1[contains(concat(' ', normalize-space(@class), ' '), ' film-name ')]");
        $title = $titleNode ? trim($titleNode->textContent) : '';

        $img = $this->firstNode($xpath, "//*[contains(concat(' ', normalize-space(@class), ' '), ' anisc-poster ')]//img");
        $poster = null;
        if ($img instanceof DOMElement) {
            $poster = $this->resolveAttrUrl($img, 'data-src', $baseUrl);
            if ($poster === '') {
                $poster = $this->resolveAttrUrl($img, 'src', $baseUrl);
            }
            if ($poster === '') {
                $poster = null;
            }
        }

        $plotNode = $this->firstNode($xpath, "//*[contains(concat(' ', normalize-space(@class), ' '), ' film-description ')]//*[contains(concat(' ', normalize-space(@class), ' '), ' text ')]")
            ?? $this->firstNode($xpath, "//*[contains(concat(' ', normalize-space(@class), ' '), ' film-description ')]");
        $plot = $plotNode ? trim($plotNode->textContent) : '';

        $watchNode = $this->firstNode($xpath, "//a[contains(concat(' ', normalize-space(@class), ' '), ' btn-play ') and @href and not(contains(concat(' ', normalize-space(@class), ' '), ' custom-button-sub '))]")
            ?? $this->firstNode($xpath, "//a[contains(@href, '/tap-')]");
        $watchUrl = $watchNode instanceof DOMElement ? $this->resolveAttrUrl($watchNode, 'href', $baseUrl) : '';

        return [
            'title' => $title,
            'posterUrl' => $poster,
            'plot' => $plot !== '' ? $plot : null,
            'watchUrl' => $watchUrl !== '' ? $watchUrl : null,
        ];
    }

    /**
     * @return array{
     *   episodes: array<int, array{name: string, url: string, group: string, number: ?int}>,
     *   sources: array<int, array{name: string, url: string, serverKey: string}>
     * }
     */
    public function parseEpisodePage(string $html, string $baseUrl): array
    {
        $xpath = $this->createXPath($html);
        $episodes = [];
        $seenEpisodes = [];

        $groups = [
            'top-comment' => 'Thuyết Minh',
            'new-comment' => 'Vietsub',
        ];
        foreach ($groups as $id => $group) {
            $nodes = $xpath->query("//*[@id='{$id}']//a[contains(concat(' ', normalize-space(@class), ' '), ' ssl-item ') and contains(concat(' ', normalize-space(@class), ' '), ' ep-item ') and @href]");
            if ($nodes === false) {
                continue;
            }
            foreach ($nodes as $node) {
                if (! $node instanceof DOMElement) {
                    continue;
                }
                $ep = $this->toEpisode($xpath, $node, $group, $baseUrl);
                if ($ep === null) {
                    continue;
                }
                $key = $ep['group'].'|'.$ep['url'];
                if (! isset($seenEpisodes[$key])) {
                    $seenEpisodes[$key] = true;
                    $episodes[] = $ep;
                }
            }
        }

        if ($episodes === []) {
            $fallbackNodes = $xpath->query("//*[@id='episodes-content']//a[contains(concat(' ', normalize-space(@class), ' '), ' ssl-item ') and contains(concat(' ', normalize-space(@class), ' '), ' ep-item ') and @href]");
            if ($fallbackNodes !== false) {
                foreach ($fallbackNodes as $node) {
                    if (! $node instanceof DOMElement) {
                        continue;
                    }
                    $ep = $this->toEpisode($xpath, $node, 'Thuyết Minh', $baseUrl);
                    if ($ep === null) {
                        continue;
                    }
                    $key = $ep['group'].'|'.$ep['url'];
                    if (! isset($seenEpisodes[$key])) {
                        $seenEpisodes[$key] = true;
                        $episodes[] = $ep;
                    }
                }
            }
        }

        $sources = [];
        $seenSources = [];
        $sourceNodes = $xpath->query("//*[@id='list_sv']//*[contains(concat(' ', normalize-space(@class), ' '), ' btn3dsv ') and @data-src]");
        if ($sourceNodes !== false) {
            foreach ($sourceNodes as $node) {
                if (! $node instanceof DOMElement) {
                    continue;
                }
                $url = $this->resolveAttrUrl($node, 'data-src', $baseUrl);
                if ($url === '') {
                    continue;
                }
                $displayName = trim($node->textContent) !== '' ? trim($node->textContent) : 'YANHH3D';
                $serverKey = trim($node->getAttribute('name'));
                if ($serverKey === '') {
                    $idAttr = trim($node->getAttribute('id'));
                    $serverKey = str_starts_with($idAttr, 'sv_') ? trim(substr($idAttr, 3)) : $idAttr;
                }
                if ($serverKey === '') {
                    $serverKey = $displayName;
                }

                $dedupKey = $serverKey.'|'.$displayName.'|'.$url;
                if (isset($seenSources[$dedupKey])) {
                    continue;
                }
                $seenSources[$dedupKey] = true;
                $sources[] = [
                    'name' => $displayName,
                    'url' => $url,
                    'serverKey' => $serverKey,
                ];
            }
        }

        return [
            'episodes' => $episodes,
            'sources' => $sources,
        ];
    }

    /**
     * @return array<int, string>
     */
    public function parsePlayerSources(string $html, ?string $wrapperUrl = null): array
    {
        $xpath = $this->createXPath($html);
        $base = $wrapperUrl ?? '';
        $candidates = [];

        $dataStreams = $xpath->query('//*[@data-stream]');
        if ($dataStreams !== false) {
            foreach ($dataStreams as $el) {
                if (! $el instanceof DOMElement) {
                    continue;
                }
                $val = $this->resolveAttrUrl($el, 'data-stream', $base);
                if ($val !== '') {
                    $candidates[] = $val;
                }
            }
        }

        $obfs = $xpath->query('//*[@data-obf]');
        if ($obfs !== false) {
            foreach ($obfs as $el) {
                if (! $el instanceof DOMElement) {
                    continue;
                }
                $payload = trim($el->getAttribute('data-obf'));
                if ($payload === '') {
                    continue;
                }
                $decoded = base64_decode($payload, true);
                if ($decoded !== false) {
                    $json = json_decode($decoded, true);
                    if (is_array($json) && ! empty($json['pU']) && is_string($json['pU'])) {
                        $candidates[] = trim($json['pU']);
                    }
                }
            }
        }

        $scripts = $xpath->query('//script');
        $scriptText = '';
        if ($scripts !== false) {
            foreach ($scripts as $s) {
                $scriptText .= "\n".$s->textContent;
            }
        }

        $patterns = [
            '/\bstreamURL\s*=\s*["\']([^"\']+)["\']/',
            '/\bcccc\s*=\s*["\']([^"\']+)["\']/',
            '/["\']file["\']\s*:\s*["\']([^"\']+)["\']/',
            '/\bfile\s*:\s*["\']([^"\']+)["\']/',
        ];
        foreach ($patterns as $pattern) {
            if (preg_match_all($pattern, $scriptText, $matches) > 0) {
                foreach ($matches[1] as $raw) {
                    $candidates[] = $this->decodeJsUrl($raw);
                }
            }
        }

        $storage = 'drive';
        if ($wrapperUrl !== null && $wrapperUrl !== '') {
            $query = parse_url($wrapperUrl, PHP_URL_QUERY);
            if (is_string($query)) {
                parse_str($query, $qp);
                if (! empty($qp['storage']) && is_string($qp['storage']) && preg_match('/^[a-zA-Z0-9_-]+$/', $qp['storage']) === 1) {
                    $storage = $qp['storage'];
                }
            }
        }

        if (preg_match_all('/\bm3u8Url\s*=\s*`([^`\r\n]+)`/', $scriptText, $tplMatches) > 0) {
            foreach ($tplMatches[1] as $tpl) {
                $needle = '.m3u8?storage=${storage}';
                if (str_ends_with(strtolower($tpl), strtolower($needle))) {
                    $candidates[] = substr($tpl, 0, -strlen('${storage}')).$storage;
                }
            }
        }

        $filtered = [];
        foreach ($candidates as $url) {
            if ((str_starts_with($url, 'http://') || str_starts_with($url, 'https://')) && ! in_array($url, $filtered, true)) {
                $filtered[] = $url;
            }
        }

        return $filtered;
    }

    /**
     * @return array<int, string>
     */
    public function discoverOfficialOrigins(string $html, string $baseUrl): array
    {
        $xpath = $this->createXPath($html);
        $origins = [];
        $nodes = $xpath->query('//a[@href] | //link[@rel="canonical" and @href]');
        if ($nodes === false) {
            return [];
        }
        foreach ($nodes as $node) {
            if (! $node instanceof DOMElement) {
                continue;
            }
            $abs = $this->resolveAttrUrl($node, 'href', $baseUrl);
            $origin = YanHH3DPlaybackHelper::originOf($abs);
            if ($origin !== null && ! in_array($origin, $origins, true)) {
                $origins[] = $origin;
            }
        }

        return $origins;
    }

    /**
     * @return ?array{name: string, url: string, group: string, number: ?int}
     */
    private function toEpisode(DOMXPath $xpath, DOMElement $link, string $group, string $baseUrl): ?array
    {
        $url = $this->resolveAttrUrl($link, 'href', $baseUrl);
        if ($url === '') {
            return null;
        }
        $rawName = trim($link->getAttribute('title'));
        if ($rawName === '') {
            $sub = $this->firstNode($xpath, ".//*[contains(concat(' ', normalize-space(@class), ' '), ' ssli-order ') or contains(concat(' ', normalize-space(@class), ' '), ' ep-name ')]", $link);
            $rawName = $sub ? trim($sub->textContent) : '';
        }
        if ($rawName === '') {
            $rawName = trim($link->textContent);
        }

        if ($rawName === '') {
            $displayName = $group;
        } elseif (stripos($rawName, 'tập') === 0 || mb_stripos($rawName, 'tập', 0, 'UTF-8') === 0) {
            $displayName = $rawName;
        } else {
            $displayName = 'Tập '.$rawName;
        }

        $number = preg_match('/\d+/', $rawName, $m) === 1 ? (int) $m[0] : null;

        return [
            'name' => $displayName,
            'url' => $url,
            'group' => $group,
            'number' => $number,
        ];
    }

    private function createXPath(string $html): DOMXPath
    {
        $dom = new DOMDocument;
        $prev = libxml_use_internal_errors(true);
        $wrapped = '<?xml encoding="utf-8" ?>'.$html;
        @$dom->loadHTML($wrapped, LIBXML_NOWARNING | LIBXML_NOERROR);
        libxml_clear_errors();
        libxml_use_internal_errors($prev);

        return new DOMXPath($dom);
    }

    private function firstNode(DOMXPath $xpath, string $query, ?DOMElement $context = null): ?DOMElement
    {
        $list = $context ? $xpath->query($query, $context) : $xpath->query($query);
        if ($list === false || $list->length === 0) {
            return null;
        }
        $item = $list->item(0);

        return $item instanceof DOMElement ? $item : null;
    }

    private function resolveAttrUrl(DOMElement $el, string $attr, string $baseUrl): string
    {
        $raw = trim($el->getAttribute($attr));
        if ($raw === '') {
            return '';
        }
        if ($baseUrl === '' || preg_match('#^https?://#i', $raw) === 1) {
            return $raw;
        }

        return YanHH3DPlaybackHelper::resolveRelativeUrl($baseUrl, $raw);
    }

    private function decodeJsUrl(string $url): string
    {
        return str_replace(['\\/', '\\u0026', '\\U0026', '&amp;'], ['/', '&', '&', '&'], $url);
    }
}

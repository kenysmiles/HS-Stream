@php
    /** @var \App\DTO\MovieCardDto $card */
    $hoverPayload = json_encode($card->toArray(), JSON_UNESCAPED_UNICODE);
@endphp
<article class="hs-movie-card" data-hover-card="{{ $hoverPayload }}">
    <a href="{{ $card->detailUrl() }}" class="hs-card-poster" data-spa>
        <img src="{{ $card->posterUrl !== '' ? $card->posterUrl : $card->thumbUrl }}" alt="{{ $card->title }}" loading="lazy">
        @if($card->quality !== '')
            <span class="hs-card-quality">{{ $card->quality }}</span>
        @endif
        <div class="hs-card-badges">
            @foreach(array_slice($card->langBadges, 0, 2) as $badge)
                @php
                    $badgeClass = $badge === 'T.Minh' ? 'is-tm' : ($badge === 'L.Tiếng' ? 'is-lt' : '');
                @endphp
                <span class="{{ $badgeClass }}">{{ $badge }}</span>
            @endforeach
            @if($card->episodeBadge !== '')
                <span class="is-ep">{{ $card->episodeBadge }}</span>
            @endif
        </div>
    </a>
    <a href="{{ $card->detailUrl() }}" class="hs-card-title" data-spa>{{ $card->title }}</a>
    <p class="hs-card-sub">{{ $card->originalTitle !== '' ? $card->originalTitle : $card->providerLabel }}</p>
</article>

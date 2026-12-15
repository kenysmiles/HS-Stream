<?php

declare(strict_types=1);

namespace Tests\Feature;

use Illuminate\Support\Facades\Http;
use Tests\TestCase;

final class ExampleTest extends TestCase
{
    public function test_the_application_returns_a_successful_response(): void
    {
        Http::fake(['*' => Http::response(['items' => []], 200)]);

        $response = $this->get('/');

        $response->assertStatus(200);
    }
}

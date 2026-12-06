<?php

declare(strict_types=1);

use Rector\Config\RectorConfig;

return RectorConfig::configure()
    ->withPaths([
        __DIR__.'/src',
        __DIR__.'/tests',
    ])
    ->withPhpSets(php83: true)
    // Rector 2.9 removed the SetList constants and folded the early-return
    // rules into codeQuality.
    ->withPreparedSets(
        deadCode: true,
        codeQuality: true,
        typeDeclarations: true,
    )
    ->withSkip([
        // Don't add return types to test closures
        __DIR__.'/tests/Helpers.php',
    ]);

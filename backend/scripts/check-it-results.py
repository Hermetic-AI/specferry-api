"""Run after a clean Gradle build. Reject missing suites, filtered methods and skipped ITs."""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

required = {
    'DefaultAdminTest': {'firstLoginWorksAndExistingPasswordIsPreserved'},
    'JdbcRevisionStoreIT': {'firstWriteOnEmptyLineCreatesLineAndAssignsRevOne'},
    'ImportExportApiIt': {
        'reimportPreservesLocalFieldsAndPlacementUntilAContractFieldChanges',
        'reimportRejectsRemovingAnInUseSecurityScheme',
        'reimportTracksOperationIdAndSecurityWithoutChangingObjectId',
        'reimportPreviewsRemovedAndIncompatiblePathsAndRejectsSwappedDocuments',
        'viewerIsDeniedImportButAllowedExport',
        'previewPlanTokenGuardsStaleBaseAndDryRunDoesNotWrite',
        'concurrentSameIdempotencyKeyImportReplaysAndDifferentDocumentConflicts',
    },
}

root = Path(sys.argv[1] if len(sys.argv) > 1 else '.')
found = set()
count = failed = skipped = suites = 0
for report in root.glob('**/test-results/test/TEST-*.xml'):
    suite = ET.parse(report).getroot()
    suites += 1
    for case in suite.findall('testcase'):
        count += 1
        if case.find('skipped') is not None:
            skipped += 1
        elif case.find('failure') is not None or case.find('error') is not None:
            failed += 1
        else:
            found.add((case.get('classname').split('.')[-1], case.get('name').split('(')[0]))

missing = {(suite, method) for suite in required for method in required[suite]} - found
print(f'{suites} suites, {count} tests, {failed} failures/errors, {skipped} skipped')
for suite in required:
    print(suite, sum(1 for name, _ in found if name == suite), 'distinct passing methods')
if missing or failed or skipped:
    sys.exit(f'IT verification failed. Missing passing tests: {sorted(missing)}')
